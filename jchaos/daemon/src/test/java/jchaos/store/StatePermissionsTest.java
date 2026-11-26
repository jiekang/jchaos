package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import jchaos.config.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The state database is created owner-only, with its side files and the directories above it (architecture 11). */
class StatePermissionsTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @TempDir
    Path root;

    @Test
    void theDatabaseAndTheDirectoriesCreatedForItAreOwnerOnly() throws Exception {
        Path database = root.resolve("fresh/home").resolve(StoreBeans.DATABASE_FILE);

        try (SqliteStateStore store = SqliteStateStore.open(database, CLOCK)) {
            store.appendEvent(NewEvent.of(EventTypes.DAEMON_STARTED));

            assertThat(Files.getPosixFilePermissions(database)).isEqualTo(PrivateFiles.FILE);
            List<Path> files;
            try (var siblings = Files.list(database.getParent())) {
                files = siblings.filter(path -> path.getFileName().toString().startsWith(StoreBeans.DATABASE_FILE))
                        .toList();
            }
            assertThat(files).isNotEmpty();
            for (Path path : files) {
                assertThat(PrivateFiles.isPrivate(path)).as(path.toString()).isTrue();
            }
        }
        assertThat(Files.getPosixFilePermissions(database.getParent())).isEqualTo(PrivateFiles.DIRECTORY);
        assertThat(Files.getPosixFilePermissions(database.getParent().getParent())).isEqualTo(PrivateFiles.DIRECTORY);
    }

    @Test
    void anExistingDatabaseKeepsItsMode() throws Exception {
        Path database = root.resolve(StoreBeans.DATABASE_FILE);
        SqliteStateStore.open(database, CLOCK).close();
        var loose = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----");
        Files.setPosixFilePermissions(database, loose);

        SqliteStateStore.open(database, CLOCK).close();

        assertThat(Files.getPosixFilePermissions(database)).isEqualTo(loose);
    }
}
