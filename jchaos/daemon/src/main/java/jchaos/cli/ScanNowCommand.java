package jchaos.cli;

import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Command;

/** {@code jchaosctl scan-now}: queues a command that runs the daily scan immediately (architecture 14.4). */
@Command(name = "scan-now", mixinStandardHelpOptions = true, description = "Run the daily scan now")
public class ScanNowCommand extends WriteCommand {

    @Override
    OperatorCommand.Name command() {
        return OperatorCommand.Name.SCAN_NOW;
    }
}
