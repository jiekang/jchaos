package jchaos.result;

import java.util.List;
import java.util.Optional;
import jchaos.model.JobKind;

/**
 * A {@code result.json} that passed the schema (architecture 7.3). Every free-text field is untrusted data: it may be
 * shown on GitHub only after the daemon's own handling, and never interpreted.
 *
 * @param kind          the job kind the agent says it ran (the daemon checks it against the job)
 * @param bugId         the bug the agent says it worked on (likewise)
 * @param outcome       the verdict
 * @param security      triage only
 * @param prerequisites triage {@code ACCEPT} or {@code CANNOT_BACKPORT} only
 * @param headSha       author and fix, 40 hex characters
 * @param summary       1 to 4000 characters
 * @param adaptations   notes on changes made to apply the backport
 * @param build         the agent's build claim, a hint only
 * @param tests         the agent's test claim, a hint only except the reviewer's re-run (G1)
 * @param findings      review findings
 */
public record JobResult(
        JobKind kind,
        String bugId,
        Outcome outcome,
        Optional<Boolean> security,
        List<Prerequisite> prerequisites,
        Optional<String> headSha,
        String summary,
        List<String> adaptations,
        Optional<Build> build,
        Optional<Tests> tests,
        List<Finding> findings) {

    public JobResult {
        prerequisites = List.copyOf(prerequisites);
        adaptations = List.copyOf(adaptations);
        findings = List.copyOf(findings);
    }

    /** A prerequisite bug; {@code commit} is absent when the agent did not name the upstream commit. */
    public record Prerequisite(String bugId, Optional<String> commit) {}

    /** {@code status} is {@code pass} or {@code fail}. */
    public record Build(String status, Optional<String> log) {}

    /** {@code status} is {@code pass}, {@code fail} or {@code skipped}. */
    public record Tests(String status, List<String> targets, Optional<String> log) {
        public Tests {
            targets = List.copyOf(targets);
        }
    }

    /** {@code severity} is {@code blocker}, {@code major} or {@code minor}. */
    public record Finding(String severity, String file, String note) {}
}
