package jchaos.watch.triggers;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import jchaos.store.CiRun;

/**
 * Trigger T14: Infrastructure CI faults: CI run did not start within start-timeout, was cancelled or timed out
 * (GitHub conclusion {@code cancelled} or {@code timed_out}), or did not complete within ci timeout
 * (architecture 5.2, 8.3). T8 leaves these runs to T14.
 */
public final class T14CiUnavailableTrigger {

    public enum Action {
        RETRIGGER_CI,
        FAIL_CI_UNAVAILABLE,
        WAIT
    }

    private T14CiUnavailableTrigger() {}

    public static String fingerprint(int prNumber, String headSha) {
        return prNumber + headSha;
    }

    /**
     * Evaluates CI infrastructure availability.
     *
     * @param prNumber         PR number
     * @param headSha          head SHA of the PR
     * @param pushTime         time the head SHA was pushed
     * @param ciRun            observed CI run, if any
     * @param now              current time
     * @param startTimeout     start timeout (ci.start-timeout, default 30m)
     * @param ciTimeout        completion timeout (ci.timeout, default 240m)
     * @param ciRetriggers     number of CI retriggers already used for this candidate
     * @param maxCiRetriggers  maximum CI retriggers allowed (limits.max-ci-retriggers, default 2)
     * @return Action to take
     */
    public static Action evaluate(
            int prNumber,
            String headSha,
            Instant pushTime,
            Optional<CiRun> ciRun,
            Instant now,
            Duration startTimeout,
            Duration ciTimeout,
            int ciRetriggers,
            int maxCiRetriggers) {
        boolean fault = false;

        if (ciRun.isEmpty()) {
            if (Duration.between(pushTime, now).compareTo(startTimeout) > 0) {
                fault = true;
            }
        } else {
            CiRun run = ciRun.get();
            String conclusion = run.conclusion().orElse("");
            if ("cancelled".equalsIgnoreCase(conclusion) || "timed_out".equalsIgnoreCase(conclusion)) {
                fault = true;
            } else if (!"completed".equalsIgnoreCase(run.status().orElse(""))) {
                if (Duration.between(pushTime, now).compareTo(ciTimeout) > 0) {
                    fault = true;
                }
            }
        }

        if (!fault) {
            return Action.WAIT;
        }

        if (ciRetriggers < maxCiRetriggers) {
            return Action.RETRIGGER_CI;
        } else {
            return Action.FAIL_CI_UNAVAILABLE;
        }
    }
}
