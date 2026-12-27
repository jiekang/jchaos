package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import jchaos.config.PrivateFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The single-instance lock of architecture 3.1. */
class InstanceLockTest {

    @TempDir
    Path home;

    @Test
    void secondAcquireIsRefusedUntilTheFirstIsClosed() throws Exception {
        Path file = home.resolve(InstanceLock.FILE_NAME);

        InstanceLock first = InstanceLock.acquire(file);
        assertThat(InstanceLock.isHeld(file)).isTrue();
        assertThatThrownBy(() -> InstanceLock.acquire(file)).isInstanceOf(InstanceLock.AlreadyRunningException.class);

        first.close();
        assertThat(InstanceLock.isHeld(file)).isFalse();
        InstanceLock.acquire(file).close();
    }

    @Test
    void isHeldIsFalseWithoutAFile() {
        assertThat(InstanceLock.isHeld(home.resolve(InstanceLock.FILE_NAME))).isFalse();
    }

    @Test
    void theLockFileAndTheDirectoriesAboveItAreOwnerOnly() throws Exception {
        Path file = home.resolve("new/home").resolve(InstanceLock.FILE_NAME);

        InstanceLock.acquire(file).close();

        assertThat(Files.getPosixFilePermissions(file)).isEqualTo(PrivateFiles.FILE);
        assertThat(Files.getPosixFilePermissions(file.getParent())).isEqualTo(PrivateFiles.DIRECTORY);
        assertThat(Files.getPosixFilePermissions(file.getParent().getParent())).isEqualTo(PrivateFiles.DIRECTORY);
    }

    @Test
    void acquireWithAWaitTakesTheLockOnceItIsReleasedAndGivesUpAfterTheWait() throws Exception {
        Path file = home.resolve(InstanceLock.FILE_NAME);
        InstanceLock first = InstanceLock.acquire(file);

        long start = System.nanoTime();
        assertThatThrownBy(() -> InstanceLock.acquire(file, Duration.ofMillis(200)))
                .isInstanceOf(InstanceLock.AlreadyRunningException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(200));

        Thread release = Thread.ofPlatform().start(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            first.close();
        });
        InstanceLock second = InstanceLock.acquire(file, Duration.ofSeconds(10));
        release.join();
        second.close();
    }

    @Test
    void createsMissingParentDirectories() throws Exception {
        Path file = home.resolve("a/b").resolve(InstanceLock.FILE_NAME);

        try (InstanceLock lock = InstanceLock.acquire(file)) {
            assertThat(lock.path()).isEqualTo(file);
        }
        assertThat(file).exists();
    }
}
