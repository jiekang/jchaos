package jchaos.cli;

import jakarta.inject.Inject;
import java.util.concurrent.Callable;
import jchaos.config.JchaosConfig;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/** {@code jchaosctl jobs}: the running, queued and recent jobs, read-only (architecture 10.2). */
@Command(name = "jobs", mixinStandardHelpOptions = true, description = "List the running, queued and recent jobs")
public class JobsCommand implements Callable<Integer> {

    @Inject
    JchaosConfig config;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        JobsReport.render(config.home()).forEach(spec.commandLine().getOut()::println);
        return 0;
    }
}
