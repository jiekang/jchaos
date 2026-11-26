package jchaos.ops;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Set;
import jchaos.config.PrivateFiles;

/**
 * The single-instance lock of architecture 3.1: an exclusive OS lock on {@code $JCHAOS_HOME/jchaosd.lock}. The kernel
 * releases it when the process dies, however it dies, so a stale file never blocks a restart.
 */
public final class InstanceLock implements AutoCloseable {

    public static final String FILE_NAME = "jchaosd.lock";

    /**
     * How long the daemon waits for the lock at startup before it concludes that another instance runs. {@link
     * #isHeld} (behind {@code jchaosctl status}) takes the lock for a moment to find out whether the daemon holds it,
     * and a start that meets that probe must not be refused for it.
     */
    public static final Duration STARTUP_WAIT = Duration.ofSeconds(2);

    private static final long RETRY_NANOS = Duration.ofMillis(50).toNanos();

    private final Path path;
    private final FileChannel channel;
    private final FileLock lock;

    private InstanceLock(Path path, FileChannel channel, FileLock lock) {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Takes the lock.
     *
     * @throws AlreadyRunningException if another process (or this one) holds it
     * @throws IOException             if the file cannot be created
     */
    public static InstanceLock acquire(Path file) throws IOException {
        PrivateFiles.createDirectories(file.toAbsolutePath().getParent());
        FileChannel channel = FileChannel.open(
                file, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE), PrivateFiles.fileAttribute());
        try {
            FileLock lock = channel.tryLock();
            if (lock == null) {
                channel.close();
                throw new AlreadyRunningException(file);
            }
            return new InstanceLock(file, channel, lock);
        } catch (OverlappingFileLockException e) {
            channel.close();
            throw new AlreadyRunningException(file);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Takes the lock, retrying for up to {@code wait} while another process holds it.
     *
     * @throws AlreadyRunningException if the lock is still held when {@code wait} has passed
     * @throws IOException             if the file cannot be created
     */
    public static InstanceLock acquire(Path file, Duration wait) throws IOException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            try {
                return acquire(file);
            } catch (AlreadyRunningException e) {
                if (System.nanoTime() - deadline >= 0) {
                    throw e;
                }
            }
            try {
                Thread.sleep(Duration.ofNanos(RETRY_NANOS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AlreadyRunningException(file);
            }
        }
    }

    /**
     * Whether some process holds the lock of {@code file}: how {@code jchaosctl status} tells if the daemon runs. The
     * probe holds the lock for an instant, which {@link #acquire(Path, Duration)} waits out.
     */
    public static boolean isHeld(Path file) {
        if (!Files.exists(file)) {
            return false;
        }
        try {
            acquire(file).close();
            return false;
        } catch (AlreadyRunningException e) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    public Path path() {
        return path;
    }

    @Override
    public void close() {
        try {
            lock.release();
            channel.close();
        } catch (IOException e) {
            // The process is shutting down: the kernel drops the lock when the file descriptor goes.
        }
    }

    /** Another instance holds the lock. */
    public static final class AlreadyRunningException extends IOException {
        private static final long serialVersionUID = 1L;

        AlreadyRunningException(Path file) {
            super("another jchaosd instance holds " + file);
        }
    }
}
