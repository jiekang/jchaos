package jchaos.cli;

import jakarta.inject.Inject;
import java.time.Clock;
import java.util.concurrent.Callable;
import jchaos.config.JchaosConfig;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/** {@code jchaosctl status}: the mode and the last heartbeat (architecture 10.2). */
@Command(name = "status", mixinStandardHelpOptions = true, description = "Show the mode, the daemon and the heartbeat")
public class StatusCommand implements Callable<Integer> {

    @Inject
    JchaosConfig config;

    @Inject
    Clock clock;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        StatusReport.render(config.home(), config.mode(), clock).forEach(spec.commandLine().getOut()::println);
        return 0;
    }
}
