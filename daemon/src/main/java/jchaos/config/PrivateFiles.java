package jchaos.config;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/**
 * Owner-only files and directories (architecture 10.2, 11). What the daemon creates under {@code $JCHAOS_HOME} (the
 * state database, the instance lock, the directories above them) holds events, job text and log lines of untrusted
 * origin, so it is created with mode {@code 0600} and {@code 0700} whatever the umask of the process is. The deployment
 * adds {@code UMask=0077} to the service for the files that other libraries create (the log files).
 *
 * <p>Existing files and directories are never changed: {@code jchaosctl doctor} reports them instead
 * ({@code jchaos.ops.PermissionsCheck}).
 */
public final class PrivateFiles {

    public static final Set<PosixFilePermission> DIRECTORY = PosixFilePermissions.fromString("rwx------");
    public static final Set<PosixFilePermission> FILE = PosixFilePermissions.fromString("rw-------");

    private static final Set<PosixFilePermission> GROUP_AND_OTHERS = PosixFilePermissions.fromString("---rwxrwx");

    private PrivateFiles() {}

    /** The attribute for {@link java.nio.channels.FileChannel#open}: a new file is created {@code 0600}. */
    public static FileAttribute<Set<PosixFilePermission>> fileAttribute() {
        return PosixFilePermissions.asFileAttribute(FILE);
    }

    /** Creates {@code directory} and the missing parents with mode {@code 0700}. Existing directories are kept. */
    public static void createDirectories(Path directory) throws IOException {
        Files.createDirectories(directory.toAbsolutePath(), PosixFilePermissions.asFileAttribute(DIRECTORY));
    }

    /** Creates {@code file} empty with mode {@code 0600} if it does not exist. An existing file is not changed. */
    public static void createFile(Path file) throws IOException {
        Path absolute = file.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) {
            createDirectories(parent);
        }
        try {
            Files.createFile(absolute, fileAttribute());
        } catch (FileAlreadyExistsException e) {
            // Already there: the owner's choice of mode stays, doctor reports a loose one.
        }
    }

    /** Whether neither the group nor others have any access to {@code path}. */
    public static boolean isPrivate(Path path) throws IOException {
        Set<PosixFilePermission> mode = Files.getPosixFilePermissions(path);
        return GROUP_AND_OTHERS.stream().noneMatch(mode::contains);
    }
}
