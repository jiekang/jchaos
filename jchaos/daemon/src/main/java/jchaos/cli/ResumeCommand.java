package jchaos.cli;

import java.io.IOException;
import jchaos.ops.CommandFiles;
import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Command;

/** {@code jchaosctl resume}: removes {@code $JCHAOS_HOME/PAUSE} and queues the command (architecture 14.4). */
@Command(name = "resume", mixinStandardHelpOptions = true, description = "Resume dispatching")
public class ResumeCommand extends WriteCommand {

    @Override
    OperatorCommand.Name command() {
        return OperatorCommand.Name.RESUME;
    }

    @Override
    void before() throws IOException {
        CommandFiles.removePauseFile(config.home());
    }
}
