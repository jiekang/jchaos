package jchaos.ops;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import jchaos.config.JchaosConfig;
import org.jboss.logging.Logger;

/**
 * Removes the daily JSON log files that are older than {@link #RETENTION_DAYS} (architecture 12). Quarkus rotates the
 * file by day and never deletes old days: {@code max-backup-index} counts the files of one day, not the days. This bean
 * runs the prune at start and then every 24 hours. It runs on its own thread, so it does not depend on the Quarkus
 * scheduler, which stays halted until the recovery pass exists (architecture 3.3).
 */
@ApplicationScoped
public class LogRetention {

    /** Files dated before today (UTC) minus this many days are deleted. */
    public static final int RETENTION_DAYS = 90;

    static final String LOG_DIRECTORY = "logs";

    /** Rotated files: {@code jchaosd.log.<yyyy-MM-dd>.<index>}. The current file has no date and is never matched. */
    static final Pattern ROTATED = Pattern.compile("jchaosd\\.log\\.(\\d{4}-\\d{2}-\\d{2})\\.\\d+");

    private static final Logger LOG = Logger.getLogger(LogRetention.class);

    private final Path logDirectory;
    private final Clock clock;
    private ScheduledExecutorService executor;

    @Inject
    public LogRetention(JchaosConfig config, Clock clock) {
        this(config.home().resolve(LOG_DIRECTORY), clock);
    }

    LogRetention(Path logDirectory, Clock clock) {
        this.logDirectory = logDirectory;
        this.clock = clock;
    }

    /** Starts the daily prune. Does nothing if already started. */
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(
                runnable -> Thread.ofPlatform().name("log-retention").daemon(true).unstarted(runnable));
        executor.scheduleAtFixedRate(this::pruneAndLog, 0, TimeUnit.DAYS.toMillis(1), TimeUnit.MILLISECONDS);
    }

    void onShutdown(@Observes ShutdownEvent event) {
        stop();
    }

    public synchronized void stop() {
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void pruneAndLog() {
        try {
            List<String> removed = prune(logDirectory, LocalDate.now(clock));
            if (!removed.isEmpty()) {
                LOG.infof("log retention removed %d file(s): %s", removed.size(), removed);
            }
        } catch (IOException | RuntimeException e) {
            LOG.warn("log retention failed; the next run tries again", e);
        }
    }

    /**
     * Deletes the rotated log files of {@code directory} whose date is before {@code today} minus
     * {@link #RETENTION_DAYS}. Symbolic links and other non-regular files are left alone. A missing directory is not an
     * error.
     *
     * @return the names of the deleted files
     */
    static List<String> prune(Path directory, LocalDate today) throws IOException {
        List<String> removed = new ArrayList<>();
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return removed;
        }
        LocalDate cutoff = today.minusDays(RETENTION_DAYS);
        try (Stream<Path> entries = Files.list(directory)) {
            for (Path entry : entries.toList()) {
                Matcher name = ROTATED.matcher(entry.getFileName().toString());
                if (!name.matches()) {
                    continue;
                }
                LocalDate day;
                try {
                    day = LocalDate.parse(name.group(1));
                } catch (DateTimeParseException e) {
                    continue;
                }
                if (!day.isBefore(cutoff) || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                Files.deleteIfExists(entry);
                removed.add(entry.getFileName().toString());
            }
        }
        return removed;
    }
}
