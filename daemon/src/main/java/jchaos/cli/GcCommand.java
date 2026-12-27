package jchaos.cli;

import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Command;

/** {@code jchaosctl gc}: queues a command that runs the disk guard collection now (architecture 14.4). */
@Command(name = "gc", mixinStandardHelpOptions = true, description = "Run the disk guard collection now")
public class GcCommand extends WriteCommand {

    @Override
    OperatorCommand.Name command() {
        return OperatorCommand.Name.GC;
    }
}
