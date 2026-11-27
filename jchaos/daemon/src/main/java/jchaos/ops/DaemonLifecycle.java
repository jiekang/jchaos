package jchaos.ops;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.TimeZone;
import jchaos.config.EnvSecrets;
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
 * credentials are checked (the configuration was validated when Quarkus started), then the
 * single-instance lock is taken, then the database is opened and migrated, and the boot id is compared with the stored
 * one. The recovery pass (phase 6) and the resumption of the scheduler come after these steps. Until the recovery pass
 * exists the scheduler stays halted ({@code quarkus.scheduler.start-mode=halted}), so nothing is dispatched.
 */
@ApplicationScoped
public class DaemonLifecycle {

    private static final Logger LOG = Logger.getLogger(DaemonLifecycle.class);

    private final JchaosConfig config;
    private final EnvSecrets secrets;
    private final StateStore store;
    private final Path bootIdFile;
    private final Duration lockWait;

    private InstanceLock lock;
    private boolean started;

    @Inject
    public DaemonLifecycle(JchaosConfig config, EnvSecrets secrets, StateStore store) {
        this(config, secrets, store, BootId.PROC, InstanceLock.STARTUP_WAIT);
    }

    DaemonLifecycle(JchaosConfig config, EnvSecrets secrets, StateStore store, Path bootIdFile, Duration lockWait) {
        this.config = config;
        this.secrets = secrets;
        this.store = store;
        this.bootIdFile = bootIdFile;
        this.lockWait = lockWait;
    }

    /**
     * Takes the lock and opens the state. Does nothing if already started.
     *
     * @throws StartupException if the boot must stop: a missing or malformed credential, or a running instance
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
            secrets.requireValid();
        } catch (EnvSecrets.InvalidSecretsException e) {
            throw new StartupException("invalid credentials: " + e.getMessage(), e);
        }
        try {
            lock = InstanceLock.acquire(config.home().resolve(InstanceLock.FILE_NAME), lockWait);
        } catch (InstanceLock.AlreadyRunningException e) {
            throw new StartupException(e.getMessage(), e);
        } catch (IOException e) {
            throw new StartupException("cannot take the instance lock under " + config.home(), e);
        }
        try {
            recordStart();
        } catch (RuntimeException e) {
            releaseLock();
            throw e;
        }
        started = true;
        LOG.infof("jchaosd started in %s mode", config.mode().wire());
    }

    private void recordStart() {
        Optional<String> current = BootId.read(bootIdFile);
        Optional<String> previous = store.syncState(SyncKeys.BOOT_ID);
        boolean rebooted = current.isPresent() && previous.isPresent() && !current.get().equals(previous.get());
        store.run(Durability.NORMAL, writer -> {
            current.ifPresent(id -> writer.putSyncState(SyncKeys.BOOT_ID, id));
            if (rebooted) {
                writer.appendEvent(NewEvent.of(EventTypes.REBOOT_DETECTED));
            }
            writer.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED)
                    .with("mode", config.mode().wire())
                    .with("rebooted", rebooted));
        });
    }

    /** The graceful drain of architecture 3.3 step 4 starts here (phase 4); for now it records the stop. */
    void onShutdown(@Observes ShutdownEvent event) {
        stop();
    }

    public synchronized void stop() {
        if (!started) {
            return;
        }
        started = false;
        try {
            store.appendEvent(NewEvent.of(EventTypes.DAEMON_STOPPED));
        } finally {
            releaseLock();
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
