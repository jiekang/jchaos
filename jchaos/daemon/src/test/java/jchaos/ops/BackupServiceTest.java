package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.stream.Stream;
import jchaos.fakes.TestConfig;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.SqliteStateStore;
import jchaos.store.StoreBeans;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupServiceTest {

    private static final Instant NOW = Instant.parse("2027-01-20T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @TempDir
    Path home;

    private SqliteStateStore store;
    private BackupService backupService;

    @BeforeEach
    void setUp() {
        store = SqliteStateStore.open(home.resolve(StoreBeans.DATABASE_FILE), CLOCK);
        backupService = new BackupService(store, TestConfig.of(home), CLOCK);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void validateBackupPathAcceptsValidRelativePath() {
        Path valid = BackupService.validateBackupPath(home, Path.of("state.db.2027-01-20.bak"));

        assertThat(valid).isEqualTo(home.resolve("backups").resolve("state.db.2027-01-20.bak").toAbsolutePath());
    }

    @Test
    void validateBackupPathAcceptsValidAbsolutePathInsideBackups() {
        Path absolute = home.resolve("backups").resolve("custom-backup.bak");
        Path valid = BackupService.validateBackupPath(home, absolute);

        assertThat(valid).isEqualTo(absolute.toAbsolutePath());
    }

    @Test
    void validateBackupPathRejectsPathTraversalOutsideBackups() {
        assertThatThrownBy(() -> BackupService.validateBackupPath(home, Path.of("../state.db.bak")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backup target must be strictly inside");

        assertThatThrownBy(() -> BackupService.validateBackupPath(home, Path.of("../../etc/passwd")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backup target must be strictly inside");
    }

    @Test
    void validateBackupPathRejectsBackupsDirectoryItself() {
        assertThatThrownBy(() -> BackupService.validateBackupPath(home, Path.of(".")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backup target must be strictly inside");
    }

    @Test
    void validateBackupPathRejectsExistingTarget() throws IOException {
        Path backupsDir = home.resolve("backups");
        Files.createDirectories(backupsDir);
        Path existing = backupsDir.resolve("existing.bak");
        Files.writeString(existing, "existing data");

        assertThatThrownBy(() -> BackupService.validateBackupPath(home, Path.of("existing.bak")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("backup target already exists");
    }

    @Test
    void validateBackupPathRejectsSymlinks() throws IOException {
        Path backupsDir = home.resolve("backups");
        Files.createDirectories(backupsDir);

        Path otherDir = home.resolve("other");
        Files.createDirectories(otherDir);
        Path symlinkTarget = backupsDir.resolve("symlink-target.bak");
        Path realFile = otherDir.resolve("real.bak");
        Files.writeString(realFile, "real");

        try {
            Files.createSymbolicLink(symlinkTarget, realFile);
            assertThatThrownBy(() -> BackupService.validateBackupPath(home, Path.of("symlink-target.bak")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("symbolic link");
        } catch (UnsupportedOperationException ignored) {
            // OS doesn't support symlinks in test environment
        }
    }

    @Test
    void performBackupExecutesBackupAndRecordsEvent() {
        Path target = home.resolve("backups").resolve("test.bak");
        Path created = backupService.performBackup(target);

        assertThat(Files.exists(created)).isTrue();

        List<Event> events = store.eventsByType(EventTypes.BACKUP_DONE, 0, 10);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).detailJson()).isPresent();
        assertThat(events.get(0).detailJson().get()).contains(created.toString());
    }

    @Test
    void performDailyBackupUsesFormattedTimestamp() {
        Path created = backupService.performDailyBackup();

        assertThat(Files.exists(created)).isTrue();
        assertThat(created.getFileName().toString()).isEqualTo("state.db.2027-01-20-120000.bak");
    }

    @Test
    void rotateBackupsKeepsOnlySevenNewestCopies() throws IOException {
        Path backupsDir = home.resolve("backups");
        Files.createDirectories(backupsDir);

        // Create 10 dummy backup files with increasing timestamps
        for (int i = 1; i <= 10; i++) {
            Path file = backupsDir.resolve("state.db." + String.format("%02d", i) + ".bak");
            Files.writeString(file, "backup " + i);
            Files.setLastModifiedTime(file, FileTime.fromMillis(1000000L + i * 10000L));
        }

        backupService.rotateBackups();

        try (Stream<Path> list = Files.list(backupsDir)) {
            List<Path> remaining = list.filter(p -> p.toString().endsWith(".bak")).toList();
            assertThat(remaining).hasSize(BackupService.KEEP_COPIES);
            // Verify oldest files (01, 02, 03) were deleted and newest (04..10) kept
            assertThat(Files.exists(backupsDir.resolve("state.db.01.bak"))).isFalse();
            assertThat(Files.exists(backupsDir.resolve("state.db.02.bak"))).isFalse();
            assertThat(Files.exists(backupsDir.resolve("state.db.03.bak"))).isFalse();
            assertThat(Files.exists(backupsDir.resolve("state.db.10.bak"))).isTrue();
        }
    }

    // ---- WP 6.3: the daily backup

    private Path backupFile(String name, java.time.Duration age) throws IOException {
        Path backupsDir = Files.createDirectories(home.resolve("backups"));
        Path file = backupsDir.resolve(name);
        Files.writeString(file, "backup");
        Files.setLastModifiedTime(file, FileTime.from(NOW.minus(age)));
        return file;
    }

    private long backupCount() throws IOException {
        try (Stream<Path> list = Files.list(home.resolve("backups"))) {
            return list.filter(p -> p.toString().endsWith(".bak")).count();
        }
    }

    @Test
    void theFirstBackupIsMadeWhenThereIsNone() throws IOException {
        assertThat(backupService.backupIfDue()).isPresent();

        assertThat(backupCount()).isEqualTo(1);
        assertThat(store.eventsByType(EventTypes.BACKUP_DONE, 0, 10)).hasSize(1);
    }

    @Test
    void noBackupIsMadeWhileTheNewestOneIsYoungerThan24Hours() throws IOException {
        backupFile("state.db.a.bak", java.time.Duration.ofHours(23));

        assertThat(backupService.backupIfDue()).isEmpty();

        assertThat(backupCount()).isEqualTo(1);
        assertThat(store.eventsByType(EventTypes.BACKUP_DONE, 0, 10)).isEmpty();
    }

    @Test
    void aBackupIsMadeWhenTheNewestOneIsOlderThan24Hours() throws IOException {
        backupFile("state.db.a.bak", java.time.Duration.ofHours(25));

        Path created = backupService.backupIfDue().orElseThrow();

        assertThat(created.getFileName().toString()).isEqualTo("state.db.2027-01-20-120000.bak");
        assertThat(backupCount()).isEqualTo(2);
    }

    @Test
    void theNewestBackupDecidesNotTheOldestOne() throws IOException {
        backupFile("state.db.old.bak", java.time.Duration.ofDays(5));
        backupFile("state.db.new.bak", java.time.Duration.ofHours(1));

        assertThat(backupService.backupIfDue()).isEmpty();
    }

    @Test
    void filesThatAreNotBackupsDoNotCount() throws IOException {
        Path other = backupFile("notes.txt", java.time.Duration.ofMinutes(1));
        assertThat(Files.exists(other)).isTrue();

        assertThat(backupService.backupIfDue()).isPresent();
    }

    @Test
    void theBackupThatIsDueRotatesTheOldCopiesAndKeepsSeven() throws IOException {
        for (int i = 0; i < 7; i++) {
            backupFile("state.db.old" + i + ".bak", java.time.Duration.ofDays(100L + i));
        }
        // the copy that backupIfDue creates carries the wall-clock modification time, which is newer than all of these
        Path created = backupService.backupIfDue().orElseThrow();

        assertThat(backupCount()).isEqualTo(BackupService.KEEP_COPIES);
        assertThat(Files.exists(created)).isTrue();
        assertThat(Files.exists(home.resolve("backups").resolve("state.db.old6.bak"))).isFalse();
        assertThat(Files.exists(home.resolve("backups").resolve("state.db.old0.bak"))).isTrue();
    }

    @Test
    void theScheduledCheckMakesTheBackupThatIsDue() throws IOException {
        backupService.scheduledBackup();

        assertThat(backupCount()).isEqualTo(1);
    }

    @Test
    void theScheduledCheckSwallowsAFailureSoThatTheNextHourTriesAgain() throws IOException {
        // The target of this second's backup exists already, so performBackup refuses it.
        backupFile("state.db.2027-01-20-120000.bak", java.time.Duration.ofHours(48));

        backupService.scheduledBackup();

        assertThat(backupCount()).isEqualTo(1);
    }
}
