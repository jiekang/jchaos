package jchaos.cli;

import java.util.Map;
import java.util.regex.Pattern;
import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

/**
 * {@code jchaosctl cancel <bug>}: queues a command that cancels every non-terminal job of the bug and ends its
 * candidate (architecture 14.4).
 */
@Command(name = "cancel", mixinStandardHelpOptions = true, description = "Cancel the jobs and the candidate of a bug")
public class CancelCommand extends WriteCommand {

    private static final Pattern BUG_ID = Pattern.compile("^JDK-[0-9]{7,}$");

    @Parameters(index = "0", paramLabel = "<bug>", description = "The bug id, for example JDK-8212345")
    String bugId;

    @Override
    OperatorCommand.Name command() {
        return OperatorCommand.Name.CANCEL;
    }

    @Override
    Map<String, String> args() {
        return Map.of("bug_id", bugId);
    }

    @Override
    String problem() {
        return BUG_ID.matcher(bugId).matches() ? null : "not a bug id (JDK-<7 or more digits>): " + bugId;
    }
}
