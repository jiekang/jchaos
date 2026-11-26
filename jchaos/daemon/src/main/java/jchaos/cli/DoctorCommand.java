package jchaos.cli;

import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Callable;
import jchaos.config.JchaosConfig;
import jchaos.ops.DoctorCheck;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

/** {@code jchaosctl doctor}: runs every {@link DoctorCheck}, exit status 1 if one fails (architecture 10.2). */
@Command(name = "doctor", mixinStandardHelpOptions = true, description = "Check the installation")
public class DoctorCommand implements Callable<Integer> {

    @Inject
    Instance<DoctorCheck> checks;

    @Inject
    JchaosConfig config;

    @Spec
    CommandSpec spec;

    @Override
    public Integer call() {
        var out = spec.commandLine().getOut();
        out.println("mode: " + config.mode().wire());
        List<DoctorCheck> sorted = checks.stream().sorted(Comparator.comparing(DoctorCheck::name)).toList();
        boolean failed = false;
        for (DoctorCheck check : sorted) {
            DoctorCheck.Result result = run(check);
            failed |= result.status() == DoctorCheck.Status.FAIL;
            out.println("[" + result.status() + "] " + check.name() + ": " + result.message());
        }
        return failed ? 1 : 0;
    }

    private static DoctorCheck.Result run(DoctorCheck check) {
        try {
            return check.run();
        } catch (RuntimeException e) {
            // A check that crashes is a failed check; the type is enough for the operator, the log has the rest.
            return DoctorCheck.Result.fail("check crashed: " + e.getClass().getSimpleName());
        }
    }
}
