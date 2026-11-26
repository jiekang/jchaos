package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import jchaos.config.JchaosConfig;

/** Free space under {@code $JCHAOS_HOME} against {@code limits.min-free-gb} (architecture 10.1, 10.2). */
@ApplicationScoped
public class DiskSpaceCheck implements DoctorCheck {

    private static final long GIB = 1L << 30;

    private final JchaosConfig config;

    @Inject
    public DiskSpaceCheck(JchaosConfig config) {
        this.config = config;
    }

    @Override
    public String name() {
        return "disk space";
    }

    @Override
    public Result run() {
        Path home = config.home();
        if (!Files.isDirectory(home)) {
            return Result.fail(home + " does not exist");
        }
        try {
            long free = Files.getFileStore(home).getUsableSpace();
            long required = config.limits().minFreeGb() * GIB;
            String message = free / GIB + " GiB free, " + config.limits().minFreeGb() + " GiB required";
            return free >= required ? Result.pass(message) : Result.fail(message);
        } catch (IOException e) {
            return Result.fail("cannot read the free space of " + home);
        }
    }
}
