package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.git.GitCommand;
import jchaos.git.GitVersion;
import jchaos.git.ProcessException;
import jchaos.git.ProcessResult;
import jchaos.git.ProcessRunner;

/**
 * The {@code git} version check (architecture 9.1 rule 3): the daemon runs git on repositories that an agent has
 * touched, so it needs the 2024 security fixes, which are in 2.45.1 and later. {@code jchaosctl doctor} and the
 * startup of the daemon both refuse an older git.
 */
@ApplicationScoped
public class GitVersionCheck implements DoctorCheck {

    private final ProcessRunner runner;
    private final JchaosConfig config;

    @Inject
    public GitVersionCheck(ProcessRunner runner, JchaosConfig config) {
        this.runner = runner;
        this.config = config;
    }

    @Override
    public String name() {
        return "git version";
    }

    @Override
    public Result run() {
        ProcessResult result;
        try {
            result = runner.run(GitCommand.withoutRepository(config.home())
                    .timeout(Duration.ofSeconds(10))
                    .spec("version"));
        } catch (ProcessException e) {
            return Result.fail("git cannot be run");
        }
        Optional<GitVersion> version = result.success() ? GitVersion.parse(result.stdout()) : Optional.empty();
        if (version.isEmpty()) {
            return Result.fail("git did not report a version");
        }
        GitVersion minimum = GitCommand.MINIMUM_VERSION;
        return version.get().atLeast(minimum)
                ? Result.pass("git " + version.get())
                : Result.fail("git " + version.get() + " is older than " + minimum);
    }
}
