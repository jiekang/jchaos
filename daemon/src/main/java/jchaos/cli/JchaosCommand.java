package jchaos.cli;

import io.quarkus.picocli.runtime.annotations.TopCommand;
import io.quarkus.runtime.Quarkus;
import jakarta.inject.Inject;
import java.util.concurrent.Callable;
import jchaos.ops.DaemonLifecycle;
import jchaos.ops.LogRetention;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/**
 * The entry point of the application. With no subcommand it runs the daemon ({@code jchaosd}: {@code java -jar
 * quarkus-run.jar}, architecture 10.2); with a subcommand it is {@code jchaosctl}, which starts neither the lock nor
 * the scheduler nor the writer (architecture 3.1.1).
 */
@TopCommand
@Command(
        name = "jchaos",
        mixinStandardHelpOptions = true,
        description = "Run the jchaos daemon (no subcommand) or the operator CLI",
        subcommands = {
            StatusCommand.class,
            JobsCommand.class,
            DoctorCommand.class,
            PauseCommand.class,
            ResumeCommand.class,
            ScanNowCommand.class,
            CancelCommand.class,
            GcCommand.class,
            ReleaseVerifyCommand.class
        })
public class JchaosCommand implements Callable<Integer> {

    @Inject
    DaemonLifecycle lifecycle;

    @Inject
    LogRetention logRetention;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        try {
            lifecycle.start();
        } catch (DaemonLifecycle.StartupException e) {
            spec.commandLine().getErr().println("jchaosd: " + e.getMessage());
            return 1;
        }
        logRetention.start();
        Quarkus.waitForExit();
        return 0;
    }
}
