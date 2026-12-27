package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.store.StoreBeans;

/**
 * {@code $JCHAOS_HOME} and what the daemon keeps in it are closed to the group and to others (architecture 10.2, 11):
 * the state database and the logs hold job text, events and agent output. A directory that is not private exposes
 * everything below it, so the home directory is the check that matters; the files are checked as well, because they can
 * outlive a loosened directory. Reports names, never contents.
 */
@ApplicationScoped
public class PermissionsCheck implements DoctorCheck {

    /** Entries of the home directory that hold state, with the SQLite side files. */
    static final List<String> ENTRIES = List.of(
            StoreBeans.DATABASE_FILE,
            StoreBeans.DATABASE_FILE + "-wal",
            StoreBeans.DATABASE_FILE + "-shm",
            InstanceLock.FILE_NAME,
            "jchaos.properties",
            "logs");

    private final JchaosConfig config;
    private final EnvSecrets secrets;

    @Inject
    public PermissionsCheck(JchaosConfig config, EnvSecrets secrets) {
        this.config = config;
        this.secrets = secrets;
    }

    public PermissionsCheck(JchaosConfig config) {
        this(config, new EnvSecrets(Map.of()));
    }

    @Override
    public String name() {
        return "file permissions";
    }

    @Override
    public Result run() {
        Path home = config.home();
        if (!Files.isDirectory(home)) {
            return Result.skipped(home + " does not exist yet");
        }
        List<String> loose = new ArrayList<>();
        try {
            if (!PrivateFiles.isPrivate(home)) {
                loose.add("the home directory");
            }
            for (String entry : ENTRIES) {
                Path path = home.resolve(entry);
                if (Files.exists(path) && !PrivateFiles.isPrivate(path)) {
                    loose.add(entry);
                }
            }
            Optional<Path> appKey = secrets.githubAppPrivateKeyFileIfSet();
            if (appKey.isPresent() && Files.exists(appKey.get()) && !PrivateFiles.isPrivate(appKey.get())) {
                loose.add(EnvSecrets.GITHUB_APP_PRIVATE_KEY_FILE);
            }
        } catch (UnsupportedOperationException e) {
            return Result.skipped("the file system has no POSIX permissions");
        } catch (IOException e) {
            return Result.fail("cannot read the permissions under " + home);
        }
        if (loose.isEmpty()) {
            return Result.pass("owner only");
        }
        return Result.fail("group or others can access: " + String.join(", ", loose) + " (chmod go-rwx, and run the service with UMask=0077)");
    }
}
