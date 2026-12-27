package jchaos.ops;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * Validates backup paths, manages SQLite online backup execution, and maintains backup retention (architecture 3.4.5, 14.4).
 *
 * <p>Rule: {@code backupTo} targets must resolve strictly within {@code $JCHAOS_HOME/backups/}, rejecting path
 * traversals ({@code ..}) and symbolic links. Exactly 7 daily backup copies are kept.
 */
@ApplicationScoped
public class BackupService {

    public static final int KEEP_COPIES = 7;
    public static final String BACKUPS_DIR_NAME = "backups";

    private static final Logger LOG = Logger.getLogger(BackupService.class);
    private static final DateTimeFormatter TIMESTAMP_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss").withZone(ZoneOffset.UTC);

    private final StateStore store;
    private final JchaosConfig config;
    private final Clock clock;

    @Inject
    public BackupService(StateStore store, JchaosConfig config, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.config = Objects.requireNonNull(config, "config");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Validates that {@code targetPath} resolves strictly inside {@code $JCHAOS_HOME/backups/},
     * contains no {@code ..} traversals escaping the directory, and involves no symbolic links.
     *
     * @return the normalized, absolute destination path
     * @throws IllegalArgumentException if the path violates any security requirement or already exists
     */
    public static Path validateBackupPath(Path home, Path targetPath) {
        Objects.requireNonNull(home, "home");
        Objects.requireNonNull(targetPath, "targetPath");

        Path rootHome = home.toAbsolutePath().normalize();
        Path backupsDir = rootHome.resolve(BACKUPS_DIR_NAME).toAbsolutePath().normalize();

        if (Files.exists(backupsDir, LinkOption.NOFOLLOW_LINKS)
                && Files.isSymbolicLink(backupsDir)) {
            throw new IllegalArgumentException("backups directory is a symbolic link: " + backupsDir);
        }

        Path resolved = targetPath.isAbsolute()
                ? targetPath.normalize()
                : backupsDir.resolve(targetPath).normalize();

        resolved = resolved.toAbsolutePath().normalize();

        if (!resolved.startsWith(backupsDir) || resolved.equals(backupsDir)) {
            throw new IllegalArgumentException(
                    "backup target must be strictly inside " + backupsDir + ", got: " + targetPath);
        }

        // Verify none of the path components are symbolic links
        Path current = resolved.getParent();
        while (current != null && current.startsWith(backupsDir)) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("backup path contains a symbolic link component: " + current);
            }
            if (current.equals(backupsDir)) {
                break;
            }
            current = current.getParent();
        }

        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(resolved)) {
                throw new IllegalArgumentException("backup target is a symbolic link: " + resolved);
            }
            throw new IllegalArgumentException("backup target already exists: " + resolved);
        }

        return resolved;
    }

    /**
     * Performs a validated backup to the specified path and records a {@code backup_done} event.
     */
    public Path performBackup(Path targetPath) {
        Path validated = validateBackupPath(config.home(), targetPath);

        try {
            PrivateFiles.createDirectories(validated.getParent());
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot create backup parent directory", e);
        }

        store.backupTo(validated);

        store.appendEvent(NewEvent.of(EventTypes.BACKUP_DONE)
                .with("path", validated.toString()));

        LOG.infof("Database backup created successfully at: %s", validated);
        rotateBackups();
        return validated;
    }

    /**
     * Performs a daily backup with default timestamp naming to {@code $JCHAOS_HOME/backups/state.db.<timestamp>.bak}.
     */
    public Path performDailyBackup() {
        String timestamp = TIMESTAMP_FORMAT.format(Instant.now(clock));
        Path backupsDir = config.home().resolve(BACKUPS_DIR_NAME);
        Path target = backupsDir.resolve("state.db." + timestamp + ".bak");
        return performBackup(target);
    }

    /** The age after which the daily backup is due. */
    public static final Duration BACKUP_INTERVAL = Duration.ofHours(24);

    /** Checks every hour whether a backup is due; a failure is logged and tried again an hour later. */
    @Scheduled(every = "1h", identity = "jchaos-backup", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledBackup() {
        try {
            backupIfDue();
        } catch (RuntimeException e) {
            LOG.warnf("the daily backup failed: %s", e.getClass().getSimpleName());
        }
    }

    /**
     * Performs {@link #performDailyBackup} unless a backup newer than {@link #BACKUP_INTERVAL} exists in
     * {@code $JCHAOS_HOME/backups/}.
     *
     * @return the new backup, or empty if none was due
     */
    public Optional<Path> backupIfDue() {
        Instant cutoff = Instant.now(clock).minus(BACKUP_INTERVAL);
        Optional<Instant> newest = newestBackup();
        if (newest.isPresent() && newest.get().isAfter(cutoff)) {
            LOG.debugf("backup: the newest backup is from %s, none is due", newest.get());
            return Optional.empty();
        }
        LOG.debugf("backup: a daily backup is due (newest backup: %s)", newest.map(Instant::toString).orElse("none"));
        return Optional.of(performDailyBackup());
    }

    private Optional<Instant> newestBackup() {
        Path backupsDir = config.home().resolve(BACKUPS_DIR_NAME).toAbsolutePath().normalize();
        if (!Files.isDirectory(backupsDir, LinkOption.NOFOLLOW_LINKS)) {
            return Optional.empty();
        }
        try (Stream<Path> stream = Files.list(backupsDir)) {
            return stream
                    .filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p) && p.getFileName().toString().endsWith(".bak"))
                    .map(p -> {
                        try {
                            return Files.getLastModifiedTime(p).toInstant();
                        } catch (IOException e) {
                            return Instant.EPOCH;
                        }
                    })
                    .max(Comparator.naturalOrder());
        } catch (IOException e) {
            LOG.warn("Error while looking for the newest backup", e);
            return Optional.empty();
        }
    }

    /**
     * Retains at most {@link #KEEP_COPIES} newest backups in {@code $JCHAOS_HOME/backups/}, deleting older copies.
     */
    public void rotateBackups() {
        Path backupsDir = config.home().resolve(BACKUPS_DIR_NAME).toAbsolutePath().normalize();
        if (!Files.exists(backupsDir, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(backupsDir)) {
            return;
        }

        try (Stream<Path> stream = Files.list(backupsDir)) {
            List<Path> files = stream
                    .filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p) && p.getFileName().toString().endsWith(".bak"))
                    .sorted(Comparator.comparingLong((Path p) -> {
                        try {
                            return Files.getLastModifiedTime(p).toMillis();
                        } catch (IOException e) {
                            return 0L;
                        }
                    }).reversed())
                    .toList();

            if (files.size() > KEEP_COPIES) {
                List<Path> toDelete = files.subList(KEEP_COPIES, files.size());
                for (Path oldFile : toDelete) {
                    try {
                        Files.deleteIfExists(oldFile);
                        LOG.infof("Deleted rotated old backup: %s", oldFile);
                    } catch (IOException e) {
                        LOG.warnf("Could not delete rotated backup file: %s", oldFile, e);
                    }
                }
            }
        } catch (IOException e) {
            LOG.warn("Error while rotating backup files", e);
        }
    }
}
