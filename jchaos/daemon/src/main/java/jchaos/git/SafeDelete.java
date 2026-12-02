package jchaos.git;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Deletes a directory tree that an agent could write to, without ever following a symbolic link (architecture 9.1 rule
 * 4). A link is removed as a link, whatever it points to; a directory that the agent made unreadable is made
 * accessible to the owner first; and the target must lie strictly below {@code $JCHAOS_HOME} (never {@code home}
 * itself), so a corrupt record cannot name a parent directory.
 *
 * <p>The path comes from the daemon's own record of what it created, never from agent-writable metadata, and git is
 * not asked to delete anything.
 */
public final class SafeDelete {

    private static final Set<PosixFilePermission> OWNER_ALL = PosixFilePermissions.fromString("rwx------");

    private SafeDelete() {}

    /**
     * Deletes {@code target} and everything below it. A missing target is not an error.
     *
     * @throws IllegalArgumentException if {@code target} is not strictly inside {@code home}
     * @throws IOException              if something cannot be deleted
     */
    public static void deleteTree(Path home, Path target) throws IOException {
        Path root = home.toAbsolutePath().normalize();
        Path path = target.toAbsolutePath().normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IllegalArgumentException("refusing to delete outside " + root);
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        walk(path);
    }

    private static void walk(Path path) throws IOException {
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                // Not following links: this is a real directory. The owner can always change its mode back.
                Files.setPosixFilePermissions(dir, OWNER_ALL);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file); // a symbolic link is deleted, not its target
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException failure) throws IOException {
                // A directory the agent made unreadable cannot be opened: make it accessible and start again from it.
                if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
                        && !Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).containsAll(OWNER_ALL)) {
                    Files.setPosixFilePermissions(file, OWNER_ALL);
                    walk(file);
                    return FileVisitResult.CONTINUE;
                }
                throw failure;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException failure) throws IOException {
                if (failure != null) {
                    throw failure;
                }
                try {
                    Files.delete(dir);
                } catch (NoSuchFileException e) {
                    // Already gone.
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
