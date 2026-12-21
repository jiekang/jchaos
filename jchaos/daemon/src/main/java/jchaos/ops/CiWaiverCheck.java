package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jchaos.config.Confidence;
import jchaos.config.JchaosConfig;

/**
 * Shows the CI assessment and waiver keys of architecture 10.1 (section 8.3.1). It never fails: the configuration was
 * validated when the process started. A {@code min-confidence} below {@code HIGH} is called out in the message.
 */
@ApplicationScoped
public class CiWaiverCheck implements DoctorCheck {

    private final JchaosConfig config;

    @Inject
    public CiWaiverCheck(JchaosConfig config) {
        this.config = config;
    }

    @Override
    public String name() {
        return "ci waiver";
    }

    @Override
    public Result run() {
        JchaosConfig.Waiver waiver = config.ci().waiver();
        String keys = "ci.waiver.enabled=" + waiver.enabled()
                + ", ci.waiver.min-confidence=" + waiver.minConfidence()
                + ", ci.waiver.max-failed-jobs=" + waiver.maxFailedJobs()
                + ", ci.history-runs=" + config.ci().historyRuns()
                + ", limits.max-ci-assessments=" + config.limits().maxCiAssessments()
                + ", timeout.ci-assess=" + config.timeout().ciAssess()
                + ", bob.max-turns.ci-assess=" + config.bob().maxTurns().ciAssess()
                + ", bob.max-cost.ci-assess=" + config.bob().maxCost().ciAssess();
        if (waiver.minConfidence().atLeast(Confidence.HIGH)) {
            return Result.pass(keys);
        }
        return Result.pass(keys + " (warning: min-confidence below HIGH accepts more risk)");
    }
}
