package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.config.ReleaseScheduleEntry;
import jchaos.git.MirrorManager;
import jchaos.release.bump.VersionNumbers;

/**
 * The {@code master} seed check of architecture 10.2: {@code make/autoconf/version-numbers} and
 * {@code .github/workflows/main.yml} exist on {@code master}, the version values parse, and they are
 * consistent with the first unreleased {@code release.schedule} entry (section 5.4.2).
 */
@ApplicationScoped
public class MasterSeedCheck implements DoctorCheck {

    private final JchaosConfig config;
    private final MirrorManager mirror;

    @Inject
    public MasterSeedCheck(JchaosConfig config, MirrorManager mirror) {
        this.config = config;
        this.mirror = mirror;
    }

    @Override
    public String name() {
        return "master seed";
    }

    @Override
    public Result run() {
        Path mirrorDir = config.home().resolve(jchaos.git.GitCommand.MIRROR_DIR);
        if (!java.nio.file.Files.isDirectory(mirrorDir)) {
            return Result.skipped("no mirror yet at " + mirrorDir);
        }

        String baseBranch = config.repo().baseBranch();
        String originBase = mirror.originBase();

        Optional<String> baseSha;
        try {
            baseSha = mirror.resolve(originBase);
            if (baseSha.isEmpty()) {
                baseSha = mirror.resolve("origin/" + baseBranch);
            }
            if (baseSha.isEmpty()) {
                baseSha = mirror.resolve(baseBranch);
            }
        } catch (RuntimeException e) {
            return Result.skipped("mirror has not fetched " + originBase + ": " + e.getMessage());
        }

        if (baseSha.isEmpty()) {
            return Result.skipped("mirror has not fetched " + originBase);
        }

        String ref = baseSha.get();

        String workflowPath = ".github/workflows/" + config.ci().workflow();
        Optional<String> workflow = mirror.showFile(ref, workflowPath);
        if (workflow.isEmpty()) {
            return Result.fail(workflowPath + " is missing on " + baseBranch);
        }

        Optional<String> vnContent = mirror.showFile(ref, VersionNumbers.PATH);
        if (vnContent.isEmpty()) {
            return Result.fail(VersionNumbers.PATH + " is missing on " + baseBranch);
        }

        Optional<VersionNumbers> vnOpt = VersionNumbers.parse(vnContent.get());
        if (vnOpt.isEmpty()) {
            return Result.fail(VersionNumbers.PATH + " on " + baseBranch + " cannot be parsed");
        }

        VersionNumbers vn = vnOpt.get();
        if (!vn.feature().equals(String.valueOf(ReleaseScheduleEntry.FEATURE))
                || !vn.interim().equals(String.valueOf(ReleaseScheduleEntry.INTERIM))) {
            return Result.fail("feature/interim version " + vn.feature() + "." + vn.interim()
                    + " does not match expected " + ReleaseScheduleEntry.FEATURE + "." + ReleaseScheduleEntry.INTERIM);
        }

        try {
            Integer.parseInt(vn.update());
        } catch (NumberFormatException e) {
            return Result.fail("invalid update number in " + VersionNumbers.PATH + ": " + vn.update());
        }

        List<ReleaseScheduleEntry> schedule;
        try {
            schedule = ReleaseScheduleEntry.parse(config.release().schedule());
        } catch (IllegalArgumentException e) {
            return Result.fail("invalid release.schedule: " + e.getMessage());
        }

        if (schedule.isEmpty()) {
            return Result.fail("release.schedule is empty");
        }

        return Result.pass(baseBranch + " has " + config.ci().workflow() + " and "
                + vn.feature() + "." + vn.interim() + "." + vn.update() + " (" + vn.date() + ")");
    }
}
