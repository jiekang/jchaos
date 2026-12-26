package jchaos.ops;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.TimeZone;
import jchaos.config.EnvSecrets;
import jchaos.config.GithubAuth;
import jchaos.config.JchaosConfig;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * The startup and shutdown of the daemon (architecture 3.3). Started by the {@code jchaos} command with no
 * subcommand, never by a {@code StartupEvent}, so that {@code jchaosctl} (the same application in Picocli command
 * mode) does not take the lock or open the database for writing.
 *
 * <p>Startup order: the JVM time zone must be UTC (started with {@code -Duser.timezone=UTC}, architecture 10.2), then
 * credentials are checked (the configuration was validated when Quarkus started), then the startup checks run in
 * order (git version, Podman, image, egress proxy, the token scopes of a personal access token or the permissions of
 * a GitHub App, the clock; the first failure refuses the start), then the
 * single-instance lock is taken, then the database is opened and migrated, and the boot id is compared with the stored
 * one. The recovery pass and the resumption of the scheduler come after these steps; the label bootstrap and
 * the control issue come right before the scheduler resumes. Until the recovery pass
 * has run the scheduler stays halted ({@code quarkus.scheduler.start-mode=halted}), so nothing is dispatched.
 */
@ApplicationScoped
public class DaemonLifecycle {

    private static final Logger LOG = Logger.getLogger(DaemonLifecycle.class);

    @Inject
    io.quarkus.scheduler.Scheduler scheduler;

    @Inject
    jchaos.scan.DailyScheduler dailyScheduler;

    @Inject
    jchaos.publish.PublicationLoop publicationLoop;

    @Inject
    jchaos.recovery.RecoveryPass recoveryPass;

    @Inject
    jchaos.supervisor.ContainerSupervisor supervisor;

    @Inject
    Clock clock = Clock.systemUTC();

    private final JchaosConfig config;
    private final EnvSecrets secrets;
    private final StateStore store;
    private final List<DoctorCheck> startupChecks;
    private final Path bootIdFile;
    private final Duration lockWait;

    private InstanceLock lock;
    private boolean started;

    @Inject
    public DaemonLifecycle(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            GitVersionCheck gitVersion,
            PodmanCheck podman,
            ImageCheck image,
            EgressProxyCheck egressProxy,
            TokenScopesCheck tokenScopes,
            AppPermissionsCheck appPermissions,
            ClockSkewCheck clockSkew) {
        this(
                config,
                secrets,
                store,
                List.of(
                        gitVersion,
                        podman,
                        image,
                        egressProxy,
                        config.github().auth() == GithubAuth.APP ? appPermissions : tokenScopes,
                        clockSkew),
                BootId.PROC,
                InstanceLock.STARTUP_WAIT);
    }

    DaemonLifecycle(
            JchaosConfig config,
            EnvSecrets secrets,
            StateStore store,
            List<DoctorCheck> startupChecks,
            Path bootIdFile,
            Duration lockWait) {
        this.config = config;
        this.secrets = secrets;
        this.store = store;
        this.startupChecks = List.copyOf(startupChecks);
        this.bootIdFile = bootIdFile;
        this.lockWait = lockWait;
    }

    /**
     * Takes the lock and opens the state. Does nothing if already started.
     *
     * @throws StartupException if the boot must stop: a missing or malformed credential, a failed startup check, or a
     *                          running instance
     */
    public synchronized void start() {
        if (started) {
            return;
        }
        TimeZone jvmZone = TimeZone.getDefault();
        if (!ZoneOffset.UTC.equals(jvmZone.toZoneId().normalized())) {
            throw new StartupException("the JVM default time zone is " + jvmZone.getID()
                    + ", but jchaosd runs in UTC: start it with -Duser.timezone=UTC");
        }
        try {
            secrets.requireValid(config.github().auth());
        } catch (EnvSecrets.InvalidSecretsException e) {
            throw new StartupException("invalid credentials: " + e.getMessage(), e);
        }
        LOG.debugf("startup: credentials are valid, running %d startup check(s)", startupChecks.size());
        jchaos.config.JchaosConfigValidator.warnings(config, System.getenv()).forEach(LOG::warn);
        for (DoctorCheck check : startupChecks) {
            runStartupCheck(check);
        }
        try {
            LOG.debugf("startup: taking the instance lock under %s", config.home());
            lock = InstanceLock.acquire(config.home().resolve(InstanceLock.FILE_NAME), lockWait);
        } catch (InstanceLock.AlreadyRunningException e) {
            throw new StartupException(e.getMessage(), e);
        } catch (IOException e) {
            throw new StartupException("cannot take the instance lock under " + config.home(), e);
        }
        try {
            // before the first use of the store, which would create a new database over the unusable one
            jchaos.recovery.DatabaseRecovery.moveAsideIfUnusable(config.home(), clock);
            boolean rebooted = recordStart();
            LOG.debugf("startup: state opened (machine rebooted: %s), running the recovery pass", rebooted);
            // labels and the control issue; an unreachable GitHub does not refuse the start (architecture 4.3)
            Runnable bootstrap = publicationLoop == null ? () -> {} : publicationLoop::bootstrap;
            if (recoveryPass != null) {
                recoveryPass.run(rebooted, bootstrap);
            } else {
                bootstrap.run();
            }
            if (scheduler != null) {
                LOG.debugf("startup: recovery done, resuming the scheduler");
                scheduler.resume();
            }
            if (dailyScheduler != null) {
                dailyScheduler.catchUpIfNeeded();
            }
        } catch (RuntimeException e) {
            releaseLock();
            throw e;
        }
        started = true;
        LOG.infof("jchaosd started in %s mode", config.mode().wire());
    }

    /**
     * A failed or crashed check refuses the start; the message names the check and carries no secret. A skipped check
     * (for example the token scopes or the clock when GitHub is unreachable) is logged as a warning and the start goes
     * on, so that the daemon survives a GitHub outage.
     */
    private static void runStartupCheck(DoctorCheck check) {
        DoctorCheck.Result result;
        try {
            result = check.run();
        } catch (RuntimeException e) {
            throw new StartupException(check.name() + ": check crashed: " + e.getClass().getSimpleName(), e);
        }
        if (result.status() == DoctorCheck.Status.FAIL) {
            throw new StartupException(check.name() + ": " + result.message());
        }
        if (result.status() == DoctorCheck.Status.SKIPPED) {
            LOG.warnf("startup check %s skipped: %s", check.name(), result.message());
        }
    }

    private boolean recordStart() {
        Optional<String> current = BootId.read(bootIdFile);
        Optional<String> previous = store.syncState(SyncKeys.BOOT_ID);
        boolean rebooted = current.isPresent() && previous.isPresent() && !current.get().equals(previous.get());
        String mode = config.mode().wire();
        Optional<String> previousMode = store.syncState(SyncKeys.MODE).filter(stored -> !stored.equals(mode));
        store.run(Durability.NORMAL, writer -> {
            current.ifPresent(id -> writer.putSyncState(SyncKeys.BOOT_ID, id));
            writer.putSyncState(SyncKeys.MODE, mode);
            previousMode.ifPresent(from ->
                    writer.appendEvent(NewEvent.of(EventTypes.MODE_CHANGED).with("from", from).with("to", mode)));
            if (rebooted) {
                writer.appendEvent(NewEvent.of(EventTypes.REBOOT_DETECTED));
            }
            writer.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED)
                    .with("mode", config.mode().wire())
                    .with("rebooted", rebooted));
        });
        return rebooted;
    }

    /** The graceful shutdown of architecture 3.3 step 4. */
    void onShutdown(@Observes ShutdownEvent event) {
        stop();
    }

    /**
     * Pauses the scheduler (nothing is dispatched), lets the running containers finish for {@code shutdown.grace},
     * kills the rest and marks their jobs {@code INTERRUPTED}, records the stop and releases the lock. A failed drain
     * does not keep the lock: the next start's recovery pass deals with whatever is left.
     */
    public synchronized void stop() {
        if (!started) {
            return;
        }
        started = false;
        LOG.debugf("shutdown: pausing the scheduler and draining the running jobs");
        try {
            try {
                if (scheduler != null) {
                    scheduler.pause();
                }
            } catch (RuntimeException e) {
                LOG.warnf("the scheduler could not be paused: %s", e.getClass().getSimpleName());
            }
            if (supervisor != null) {
                jchaos.supervisor.ContainerSupervisor.Drained drained = supervisor.drain(config.shutdown().grace());
                LOG.infof("jchaosd drained: %d finished, %d interrupted", drained.finished(), drained.interrupted());
            }
        } catch (RuntimeException e) {
            LOG.warnf("the shutdown drain failed: %s", e.getClass().getSimpleName());
        } finally {
            try {
                store.appendEvent(NewEvent.of(EventTypes.DAEMON_STOPPED));
            } finally {
                releaseLock();
            }
        }
        LOG.info("jchaosd stopped");
    }

    private void releaseLock() {
        if (lock != null) {
            lock.close();
            lock = null;
        }
    }

    /** The boot must stop. The message is safe to print: it names no secret. */
    public static class StartupException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public StartupException(String message) {
            super(message);
        }

        public StartupException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
