package jchaos.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import jchaos.config.Mode;
import jchaos.ops.InstanceLock;
import jchaos.store.Durability;
import jchaos.store.SqliteStateStore;
import jchaos.store.StateStore;
import jchaos.store.StoreBeans;
import jchaos.store.SyncKeys;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code jchaosctl status} prints the mode and the last heartbeat (phase 1 acceptance). */
class StatusReportTest {

    private static final Instant NOW = Instant.parse("2026-03-01T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path home;

    @Test
    void withoutADatabaseTheHeartbeatIsNever() {
        List<String> lines = StatusReport.render(home, Mode.STAGE, CLOCK);

        assertThat(lines)
                .containsExactly(
                        "mode: stage",
                        "daemon: stopped",
                        "dispatch: active",
                        "last heartbeat: never",
                        "database: not created yet");
        assertThat(home.resolve(StoreBeans.DATABASE_FILE)).doesNotExist();
    }

    @Test
    void showsTheLastWatchHeartbeatAndItsAge() {
        try (StateStore store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK)) {
            store.run(Durability.NORMAL, w -> w.putSyncState(SyncKeys.LAST_WATCH_OK, "2026-03-01T11:59:30Z"));
        }

        List<String> lines = StatusReport.render(home, Mode.PRODUCTION, CLOCK);

        assertThat(lines).contains("mode: production", "last heartbeat: 2026-03-01T11:59:30Z (30s ago)");
    }

    @Test
    void anEmptyDatabaseHasNoHeartbeat() {
        SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK).close();

        assertThat(StatusReport.render(home, Mode.STAGE, CLOCK)).contains("last heartbeat: never");
    }

    @Test
    void anUnreadableDatabaseIsReportedNotThrown() throws Exception {
        Files.writeString(home.resolve(StoreBeans.DATABASE_FILE), "this is not a database");

        List<String> lines = StatusReport.render(home, Mode.STAGE, CLOCK);

        assertThat(lines).contains("last heartbeat: unknown");
        assertThat(lines.get(lines.size() - 1)).startsWith("database: unreadable");
    }

    @Test
    void thePauseFileShowsAsPaused() throws Exception {
        Files.createFile(home.resolve(StatusReport.PAUSE_FILE));

        assertThat(StatusReport.render(home, Mode.STAGE, CLOCK)).contains("dispatch: paused (PAUSE file)");
    }

    @Test
    void aHeldLockShowsTheDaemonAsRunning() throws Exception {
        InstanceLock lock = InstanceLock.acquire(home.resolve(InstanceLock.FILE_NAME));
        assertThat(StatusReport.render(home, Mode.STAGE, CLOCK)).contains("daemon: running");
        lock.close();
        assertThat(StatusReport.render(home, Mode.STAGE, CLOCK)).contains("daemon: stopped");
    }

    @Test
    void heartbeatAgesAreHumanReadable() {
        assertThat(StatusReport.heartbeat(Optional.of("2026-03-01T09:00:00Z"), CLOCK)).endsWith("(3h ago)");
        assertThat(StatusReport.heartbeat(Optional.of("2026-03-01T11:50:00Z"), CLOCK)).endsWith("(10m ago)");
        assertThat(StatusReport.heartbeat(Optional.of("2026-03-01T13:00:00Z"), CLOCK)).endsWith("(0s ago)");
        assertThat(StatusReport.heartbeat(Optional.of("garbage"), CLOCK)).isEqualTo("unreadable");
        assertThat(StatusReport.heartbeat(Optional.empty(), CLOCK)).isEqualTo("never");
    }
}
