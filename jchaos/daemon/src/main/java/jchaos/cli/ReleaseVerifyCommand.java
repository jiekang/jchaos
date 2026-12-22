package jchaos.cli;

import java.util.Map;
import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/**
 * {@code jchaosctl release-verify <tag> <branch>}: queues a command that re-verifies a release in the
 * {@code verification_failed} state against a repaired release branch (architecture 5.4).
 */
@Command(
        name = "release-verify",
        mixinStandardHelpOptions = true,
        description = "Re-verify a failed release against a repaired release branch")
public class ReleaseVerifyCommand extends WriteCommand {

    @Parameters(index = "0", paramLabel = "<tag>", description = "The release tag, for example jdk-11.0.30")
    String tag;

    @Parameters(index = "1", paramLabel = "<branch>", description = "The release branch, for example release/jdk-11.0.30-fix")
    String branch;

    @Override
    OperatorCommand.Name command() {
        return OperatorCommand.Name.RELEASE_VERIFY;
    }

    @Override
    Map<String, String> args() {
        return Map.of("tag", tag, "branch", branch);
    }

    @Override
    String problem() {
        if (tag.isEmpty()) {
            return "the tag is empty";
        }
        return branch.startsWith("release/") && branch.length() > "release/".length()
                ? null
                : "not a release branch (release/...): " + branch;
    }
}
