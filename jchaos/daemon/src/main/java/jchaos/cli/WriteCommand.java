package jchaos.cli;

import jakarta.inject.Inject;
import java.io.IOException;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.Callable;
import jchaos.config.JchaosConfig;
import jchaos.ops.CommandFiles;
import jchaos.ops.OperatorCommand;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * A {@code jchaosctl} command that changes state. It never touches the database or GitHub: it hands a command file to
 * the daemon (architecture 14.4, 3.1), which applies it on its next tick. If the daemon is not running, the file waits
 * until it starts.
 */
abstract class WriteCommand implements Callable<Integer> {

    @Inject
    JchaosConfig config;

    @Inject
    Clock clock;

    @Spec
    CommandSpec spec;

    /** The command that goes into the file. */
    abstract OperatorCommand.Name command();

    /** The {@code args} of the file. */
    Map<String, String> args() {
        return Map.of();
    }

    /** @return the problem with the command line, or {@code null} if it is fine (exit status 2) */
    String problem() {
        return null;
    }

    /** Runs before the command file is written, for the effects that must work while the daemon is down. */
    void before() throws IOException {}

    @Override
    public Integer call() {
        var err = spec.commandLine().getErr();
        String problem = problem();
        if (problem != null) {
            err.println("jchaosctl: " + problem);
            return 2;
        }
        try {
            before();
            String id = CommandFiles.write(config.home(), clock, command(), args());
            spec.commandLine().getOut().println("queued " + command().wire() + " (" + id + ")");
            return 0;
        } catch (IOException e) {
            err.println("jchaosctl: cannot write the command: " + e.getClass().getSimpleName());
            return 1;
        }
    }
}
