package jchaos.watch.triggers;

import jchaos.result.JobResult;
import jchaos.result.Outcome;

/**
 * Trigger T11: Reviewer verdict APPROVE (architecture 5.2, 8.3 Gate G1).
 */
public final class T11ApproveTrigger {

    private T11ApproveTrigger() {}

    /**
     * Evaluates whether a review result satisfies G1 approval.
     */
    public static boolean evaluate(JobResult reviewResult) {
        if (reviewResult == null) {
            return false;
        }

        if (reviewResult.outcome() != Outcome.APPROVE) {
            return false;
        }

        // No blocker or major findings
        if (reviewResult.findings() != null) {
            for (JobResult.Finding finding : reviewResult.findings()) {
                if ("blocker".equalsIgnoreCase(finding.severity()) || "major".equalsIgnoreCase(finding.severity())) {
                    return false;
                }
            }
        }

        // Test verdict check
        if (reviewResult.tests().isPresent()) {
            JobResult.Tests tests = reviewResult.tests().get();
            if ("fail".equalsIgnoreCase(tests.status())) {
                return false;
            }
            if ("skipped".equalsIgnoreCase(tests.status())) {
                if (reviewResult.summary() == null || reviewResult.summary().isBlank()) {
                    return false;
                }
            }
        }

        return true;
    }
}
