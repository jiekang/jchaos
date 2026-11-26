package jchaos.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import jchaos.config.Mode;
import jchaos.ops.InstanceLock;
import jchaos.store.ReadOnlyState;
import jchaos.store.StoreBeans;
import jchaos.store.StoreException;
import jchaos.store.SyncKeys;

/**
 * The text of {@code jchaosctl status}: the mode, whether the daemon runs, whether dispatching is paused, and the
 * heartbeat of the watcher ({@code last_watch_ok}, architecture 12). Reads only; it opens the database read-only and
 * never writes (architecture 3.1).
 */
public final class StatusReport {

    public static final String PAUSE_FILE = "PAUSE";

    private StatusReport() {}

    public static List<String> render(Path home, Mode mode, Clock clock) {
        List<String> lines = new ArrayList<>();
        lines.add("mode: " + mode.wire());
        lines.add("daemon: " + (InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME)) ? "running" : "stopped"));
        lines.add("dispatch: " + (Files.exists(home.resolve(PAUSE_FILE)) ? "paused (PAUSE file)" : "active"));

        Path database = home.resolve(StoreBeans.DATABASE_FILE);
        if (!Files.isRegularFile(database)) {
            lines.add("last heartbeat: never");
            lines.add("database: not created yet");
            return lines;
        }
        try (ReadOnlyState state = ReadOnlyState.open(database)) {
            lines.add("last heartbeat: " + heartbeat(state.syncState(SyncKeys.LAST_WATCH_OK), clock));
            lines.add("database: " + database);
        } catch (StoreException e) {
            lines.add("last heartbeat: unknown");
            lines.add("database: unreadable (" + e.getMessage() + ")");
        }
        return lines;
    }

    static String heartbeat(Optional<String> stored, Clock clock) {
        if (stored.isEmpty() || stored.get().isBlank()) {
            return "never";
        }
        try {
            Instant at = Instant.parse(stored.get());
            return at + " (" + age(Duration.between(at, clock.instant())) + " ago)";
        } catch (DateTimeParseException e) {
            return "unreadable";
        }
    }

    private static String age(Duration duration) {
        long seconds = Math.max(0, duration.getSeconds());
        if (seconds < 120) {
            return seconds + "s";
        }
        if (seconds < 7200) {
            return seconds / 60 + "m";
        }
        return seconds / 3600 + "h";
    }
}
