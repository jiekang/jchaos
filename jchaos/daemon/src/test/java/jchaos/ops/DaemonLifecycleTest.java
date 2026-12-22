package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.fakes.TestConfig;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.SqliteStateStore;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Startup and shutdown of architecture 3.3: the phase 1 acceptance bullets about the daemon. */
class DaemonLifecycleTest {

    private static final Map<String, String> KEYS =
            Map.of("GITHUB_API_KEY", "ghp_0123456789abcdefghij", "BOB_API_KEY", "bob-key-value-1234");

    @TempDir
    Path home;

    private JchaosConfig config;
    private Path bootIdFile;
    private StateStore store;

    @BeforeEach
    void setUp() throws Exception {
        config = TestConfig.of(home);
        bootIdFile = home.resolve("boot_id");
        Files.writeString(bootIdFile, "boot-1\n");
        store = SqliteStateStore.open(home.resolve("state.db"), Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    private static DoctorCheck check(String name, DoctorCheck.Result result) {
        return new DoctorCheck() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public Result run() {
                return result;
            }
        };
    }

    private List<DoctorCheck> startupChecks = List.of(
            check("git version", DoctorCheck.Result.pass("git 2.56.1")),
            check("podman", DoctorCheck.Result.pass("podman info succeeded")),
            check("image", DoctorCheck.Result.pass("jchaos-agent:1, Bob stub")),
            check("egress proxy", DoctorCheck.Result.pass("reachable")));

    private DaemonLifecycle lifecycle(Map<String, String> environment) {
        return lifecycle(environment, Duration.ofMillis(100));
    }

    private DaemonLifecycle lifecycle(Map<String, String> environment, Duration lockWait) {
        return new DaemonLifecycle(config, new EnvSecrets(environment), store, startupChecks, bootIdFile, lockWait);
    }

    private List<String> eventTypes() {
        return store.eventsByType(EventTypes.DAEMON_STARTED, 0, 100).stream().map(Event::type).toList();
    }

    @Test
    void startRefusesAJvmTimeZoneThatIsNotUtc() {
        TimeZone previous = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"));
        try {
            assertThatThrownBy(() -> lifecycle(KEYS).start())
                    .isInstanceOf(DaemonLifecycle.StartupException.class)
                    .hasMessageContaining("-Duser.timezone=UTC");
        } finally {
            TimeZone.setDefault(previous);
        }
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isFalse();
    }

    @Test
    void startRefusesAGitThatIsTooOld() {
        startupChecks = List.of(check("git version", DoctorCheck.Result.fail("git 2.39.0 is older than 2.45.1")));

        assertThatThrownBy(() -> lifecycle(KEYS).start())
                .isInstanceOf(DaemonLifecycle.StartupException.class)
                .hasMessageContaining("git version: git 2.39.0 is older than 2.45.1");
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isFalse();
    }

    @Test
    void aSkippedCheckDoesNotRefuseTheStart() {
        startupChecks = List.of(
                check("git version", DoctorCheck.Result.pass("git 2.56.1")),
                check("token scopes", DoctorCheck.Result.skipped("cannot reach GitHub")),
                check("clock skew", DoctorCheck.Result.skipped("GitHub rate limited")));
        DaemonLifecycle lifecycle = lifecycle(KEYS);

        lifecycle.start();
        try {
            assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isTrue();
        } finally {
            lifecycle.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"podman", "image", "egress proxy"})
    void startRefusesWhenAPodmanImageOrEgressCheckFailsAndTakesNothing(String failing) {
        startupChecks = List.of(
                check("git version", DoctorCheck.Result.pass("git 2.56.1")),
                check("podman", failing.equals("podman") ? DoctorCheck.Result.fail("podman info failed") : DoctorCheck.Result.pass("ok")),
                check("image", failing.equals("image") ? DoctorCheck.Result.fail("not present") : DoctorCheck.Result.pass("ok")),
                check("egress proxy", failing.equals("egress proxy") ? DoctorCheck.Result.fail("not reachable") : DoctorCheck.Result.pass("ok")));

        assertThatThrownBy(() -> lifecycle(KEYS).start())
                .isInstanceOf(DaemonLifecycle.StartupException.class)
                .hasMessageStartingWith(failing + ": ");

        assertThat(Files.exists(home.resolve(InstanceLock.FILE_NAME))).isFalse();
        assertThat(eventTypes()).isEmpty();
    }

    @Test
    void aSkippedCheckDoesNotRefuseTheStartAndACrashingCheckDoes() {
        startupChecks = List.of(check("podman", DoctorCheck.Result.skipped("not applicable")));
        DaemonLifecycle daemon = lifecycle(KEYS);
        daemon.start();
        daemon.stop();

        startupChecks = List.of(new DoctorCheck() {
            @Override
            public String name() {
                return "image";
            }

            @Override
            public Result run() {
                throw new IllegalStateException("secret-looking detail");
            }
        });

        assertThatThrownBy(() -> lifecycle(KEYS).start())
                .isInstanceOf(DaemonLifecycle.StartupException.class)
                .hasMessage("image: check crashed: IllegalStateException");
    }

    @Test
    void startTakesTheLockAndRecordsTheStart() {
        DaemonLifecycle daemon = lifecycle(KEYS);

        daemon.start();

        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isTrue();
        List<Event> started = store.eventsByType(EventTypes.DAEMON_STARTED, 0, 10);
        assertThat(started).hasSize(1);
        assertThat(started.get(0).detailJson()).hasValueSatisfying(json -> assertThat(json)
                .contains("\"mode\":\"stage\"")
                .contains("\"rebooted\":false"));
        assertThat(store.syncState(SyncKeys.BOOT_ID)).contains("boot-1");
        assertThat(store.countEvents(EventTypes.REBOOT_DETECTED, Instant.EPOCH)).isZero();
        daemon.stop();
    }

    @Test
    void startRecordsTheModeAndWritesModeChangedOnlyWhenItDiffersFromTheStoredMode() {
        DaemonLifecycle first = lifecycle(KEYS);
        first.start();
        first.stop();
        assertThat(store.syncState(SyncKeys.MODE)).contains("stage");
        assertThat(store.eventsByType(EventTypes.MODE_CHANGED, 0, 10)).isEmpty();

        DaemonLifecycle same = lifecycle(KEYS);
        same.start();
        same.stop();
        assertThat(store.eventsByType(EventTypes.MODE_CHANGED, 0, 10)).isEmpty();

        config = TestConfig.of(home, Map.of("jchaos.mode", "production"));
        DaemonLifecycle changed = lifecycle(KEYS);
        changed.start();
        changed.stop();

        assertThat(store.syncState(SyncKeys.MODE)).contains("production");
        assertThat(store.eventsByType(EventTypes.MODE_CHANGED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow())
                        .contains("\"from\":\"stage\"", "\"to\":\"production\""));
    }

    private jchaos.publish.PublicationLoop publicationLoop(jchaos.github.GitHubGateway gateway) {
        Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        jchaos.publish.LabelMirror labelMirror = new jchaos.publish.LabelMirror(gateway);
        return new jchaos.publish.PublicationLoop(
                new jchaos.publish.Publisher(gateway, store, labelMirror),
                gateway,
                store,
                labelMirror,
                new DailyReportGenerator(store, gateway, config, clock),
                config,
                clock);
    }

    @Test
    void startCreatesTheMissingLabelsAndTheControlIssueBeforeTheSchedulerResumes() {
        jchaos.fakes.RecordingGitHubGateway gateway = new jchaos.fakes.RecordingGitHubGateway();
        gateway.removeLabel(jchaos.github.Labels.BACKPORT);
        DaemonLifecycle daemon = lifecycle(KEYS);
        daemon.publicationLoop = publicationLoop(gateway);

        daemon.start();

        assertThat(gateway.labels()).contains(jchaos.github.Labels.BACKPORT);
        assertThat(gateway.issues().values()).extracting(jchaos.github.IssueSnapshot::title).containsExactly("[jchaos] Control");
        assertThat(store.syncState(SyncKeys.CONTROL_ISSUE)).contains("1");
        daemon.stop();
    }

    @Test
    void startDoesNotRefuseWhenGitHubIsUnreachable() {
        jchaos.fakes.RecordingGitHubGateway unreachable = new jchaos.fakes.RecordingGitHubGateway() {
            @Override
            public java.util.Set<String> labels() {
                throw new jchaos.github.GitHubUnavailableException("GitHub is down", null);
            }
        };
        DaemonLifecycle daemon = lifecycle(KEYS);
        daemon.publicationLoop = publicationLoop(unreachable);

        daemon.start();

        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isTrue();
        assertThat(eventTypes()).hasSize(1);
        assertThat(store.syncState(SyncKeys.CONTROL_ISSUE)).isEmpty();
        daemon.stop();
    }

    @Test
    void startRunsTheRecoveryPassAfterTheBootIdIsRecordedAndHandsItTheBootstrap() {
        store.run(jchaos.store.Durability.NORMAL, w -> w.putSyncState(SyncKeys.BOOT_ID, "boot-0"));
        DaemonLifecycle daemon = lifecycle(KEYS);
        List<String> calls = new java.util.ArrayList<>();
        daemon.publicationLoop = null;
        daemon.recoveryPass = new jchaos.recovery.RecoveryPass(null, null, null, null, null, null, null) {
            @Override
            public synchronized jchaos.recovery.RecoveryReport run(boolean rebooted, Runnable bootstrap) {
                calls.add("rebooted=" + rebooted + " started=" + eventTypes().size());
                bootstrap.run();
                return new jchaos.recovery.RecoveryReport(Map.of());
            }
        };

        daemon.start();

        assertThat(calls).containsExactly("rebooted=true started=1");
        daemon.stop();
    }

    @ParameterizedTest
    @ValueSource(strings = {"HIGH", "MEDIUM", "LOW"})
    void startWarnsAboutAWaiverMinConfidenceBelowHighOnly(String level) {
        config = TestConfig.of(home, Map.of("jchaos.ci.waiver.min-confidence", level));
        List<java.util.logging.LogRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(DaemonLifecycle.class.getName());
        logger.addHandler(handler);
        DaemonLifecycle daemon = lifecycle(KEYS);
        try {
            daemon.start();
            daemon.stop();
        } finally {
            logger.removeHandler(handler);
        }

        List<String> warnings = records.stream()
                .filter(r -> r.getLevel().equals(java.util.logging.Level.WARNING))
                .map(r -> new org.jboss.logmanager.formatters.PatternFormatter("%m").format((org.jboss.logmanager.ExtLogRecord) r))
                .toList();
        if (level.equals("HIGH")) {
            assertThat(warnings).isEmpty();
        } else {
            assertThat(warnings).hasSize(1);
            assertThat(warnings.get(0)).contains("jchaos.ci.waiver.min-confidence").contains(level);
        }
    }

    @Test
    void startIsIdempotent() {
        DaemonLifecycle daemon = lifecycle(KEYS);

        daemon.start();
        daemon.start();

        assertThat(eventTypes()).hasSize(1);
        daemon.stop();
    }

    @Test
    void aMissingKeyStopsTheBootBeforeTheLockAndTheDatabaseAreTouched() {
        DaemonLifecycle daemon = lifecycle(Map.of("GITHUB_API_KEY", KEYS.get("GITHUB_API_KEY")));

        assertThatThrownBy(daemon::start)
                .isInstanceOf(DaemonLifecycle.StartupException.class)
                .hasMessageContaining("BOB_API_KEY is not set")
                .hasMessageNotContaining(KEYS.get("GITHUB_API_KEY"));

        assertThat(Files.exists(home.resolve(InstanceLock.FILE_NAME))).isFalse();
        assertThat(eventTypes()).isEmpty();
    }

    @Test
    void aMalformedKeyStopsTheBootAndTheMessageNamesNoValue() {
        DaemonLifecycle daemon = lifecycle(Map.of("GITHUB_API_KEY", "ghp_abc def_LEAK", "BOB_API_KEY", KEYS.get("BOB_API_KEY")));

        assertThatThrownBy(daemon::start)
                .isInstanceOf(DaemonLifecycle.StartupException.class)
                .hasMessageContaining("GITHUB_API_KEY contains whitespace")
                .hasMessageNotContaining("LEAK");
    }

    @Test
    void aSecondInstanceIsRefusedAndTheFirstKeepsRunning() {
        DaemonLifecycle first = lifecycle(KEYS);
        first.start();

        DaemonLifecycle second = lifecycle(KEYS);
        assertThatThrownBy(second::start)
                .isInstanceOf(DaemonLifecycle.StartupException.class)
                .hasMessageContaining("another jchaosd instance holds");

        assertThat(eventTypes()).hasSize(1);
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isTrue();
        first.stop();
    }

    @Test
    void startWaitsOutAShortLockedProbeInsteadOfRefusingTheStart() throws Exception {
        // jchaosctl status takes the lock for an instant to see whether the daemon runs: a start that meets it goes on.
        Path lockFile = home.resolve(InstanceLock.FILE_NAME);
        InstanceLock probe = InstanceLock.acquire(lockFile);
        Thread release = Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            probe.close();
        });

        DaemonLifecycle daemon = lifecycle(KEYS, Duration.ofSeconds(10));
        daemon.start();
        release.join();

        assertThat(eventTypes()).hasSize(1);
        assertThat(InstanceLock.isHeld(lockFile)).isTrue();
        daemon.stop();
    }

    @Test
    void stopRecordsTheStopAndReleasesTheLockSoARestartWorks() {
        DaemonLifecycle daemon = lifecycle(KEYS);
        daemon.start();

        daemon.stop();

        assertThat(store.eventsByType(EventTypes.DAEMON_STOPPED, 0, 10)).hasSize(1);
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isFalse();

        DaemonLifecycle again = lifecycle(KEYS);
        again.start();
        assertThat(eventTypes()).hasSize(2);
        again.stop();
    }

    @Test
    void stopWithoutStartDoesNothing() {
        lifecycle(KEYS).stop();

        assertThat(store.eventsByType(EventTypes.DAEMON_STOPPED, 0, 10)).isEmpty();
    }

    @Test
    void aChangedBootIdIsARebootAndTheSameBootIdIsNot() throws Exception {
        DaemonLifecycle first = lifecycle(KEYS);
        first.start();
        first.stop();

        // a restart of the daemon alone: same boot id, no reboot
        DaemonLifecycle restarted = lifecycle(KEYS);
        restarted.start();
        restarted.stop();
        assertThat(store.countEvents(EventTypes.REBOOT_DETECTED, Instant.EPOCH)).isZero();

        // a restart after the host rebooted: a new boot id
        Files.writeString(bootIdFile, "boot-2\n");
        DaemonLifecycle afterReboot = lifecycle(KEYS);
        afterReboot.start();

        assertThat(store.eventsByType(EventTypes.REBOOT_DETECTED, 0, 10)).hasSize(1);
        assertThat(store.syncState(SyncKeys.BOOT_ID)).contains("boot-2");
        List<Event> started = store.eventsByType(EventTypes.DAEMON_STARTED, 0, 10);
        assertThat(started.get(started.size() - 1).detailJson()).hasValueSatisfying(json -> assertThat(json)
                .contains("\"rebooted\":true"));
        afterReboot.stop();
    }

    @Test
    void withoutABootIdFileNothingIsStoredAndNoRebootIsReported() {
        bootIdFile = home.resolve("missing");
        DaemonLifecycle daemon = lifecycle(KEYS);

        daemon.start();

        assertThat(store.syncState(SyncKeys.BOOT_ID)).isEmpty();
        assertThat(store.countEvents(EventTypes.REBOOT_DETECTED, Instant.EPOCH)).isZero();
        daemon.stop();
    }

    // ---- WP 6.3: the graceful drain

    /** A supervisor that records the grace period of {@code drain} and optionally fails. */
    private static final class DrainRecorder extends jchaos.supervisor.ContainerSupervisor {
        Duration grace;
        boolean fail;

        DrainRecorder() {
            super(null, null, null, null, null, null, null);
        }

        @Override
        public Drained drain(Duration grace) {
            this.grace = grace;
            if (fail) {
                throw new IllegalStateException("podman is gone");
            }
            return new Drained(1, 2);
        }
    }

    @Test
    void stopDrainsTheSupervisorForTheShutdownGraceBeforeItRecordsTheStopAndReleasesTheLock() {
        DaemonLifecycle daemon = lifecycle(KEYS);
        DrainRecorder recorder = new DrainRecorder();
        daemon.supervisor = recorder;
        daemon.start();

        daemon.stop();

        assertThat(recorder.grace).isEqualTo(config.shutdown().grace());
        assertThat(store.eventsByType(EventTypes.DAEMON_STOPPED, 0, 10)).hasSize(1);
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isFalse();
    }

    @Test
    void aFailedDrainStillRecordsTheStopAndReleasesTheLock() {
        DaemonLifecycle daemon = lifecycle(KEYS);
        DrainRecorder recorder = new DrainRecorder();
        recorder.fail = true;
        daemon.supervisor = recorder;
        daemon.start();

        daemon.stop();

        assertThat(store.eventsByType(EventTypes.DAEMON_STOPPED, 0, 10)).hasSize(1);
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isFalse();
    }

    @Test
    void aSecondStopDoesNotDrainAgain() {
        DaemonLifecycle daemon = lifecycle(KEYS);
        DrainRecorder recorder = new DrainRecorder();
        daemon.supervisor = recorder;
        daemon.start();
        daemon.stop();
        recorder.grace = null;

        daemon.stop();

        assertThat(recorder.grace).isNull();
    }
}
