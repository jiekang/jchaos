package jchaos.cli;

import java.io.IOException;
import jchaos.ops.CommandFiles;
import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Command;

/** {@code jchaosctl pause}: creates {@code $JCHAOS_HOME/PAUSE} and queues the command (architecture 14.4). */
@Command(name = "pause", mixinStandardHelpOptions = true, description = "Stop dispatching (running jobs continue)")
public class PauseCommand extends WriteCommand {

    @Override
    OperatorCommand.Name command() {
        return OperatorCommand.Name.PAUSE;
    }

    @Override
    void before() throws IOException {
        CommandFiles.createPauseFile(config.home());
    }
}
