package jchaos.result;

import java.util.List;
import java.util.Optional;
import jchaos.config.Confidence;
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
 * @param confidence    {@code ci-assess} only: how sure the assessor is
 * @param failures      {@code ci-assess} only: one entry per failed job, never empty for that kind, empty for the others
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
        List<Finding> findings,
        Optional<Confidence> confidence,
        List<Failure> failures) {

    public JobResult {
        prerequisites = List.copyOf(prerequisites);
        adaptations = List.copyOf(adaptations);
        findings = List.copyOf(findings);
        failures = List.copyOf(failures);
    }

    /** A result of any kind but {@code ci-assess}: no {@code confidence} and no {@code failures}. */
    public JobResult(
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
        this(kind, bugId, outcome, security, prerequisites, headSha, summary, adaptations, build, tests, findings,
                Optional.empty(), List.of());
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

    /**
     * One failed CI job of a {@code ci-assess} result. {@code evidence} is a verbatim log excerpt of at most 500
     * characters and {@code note} free text, both untrusted: the daemon checks {@code evidence} against its own copy of
     * the log before a waiver (W3), and takes no decision from {@code category}.
     */
    public record Failure(String job, Verdict verdict, FailureCategory category, String evidence, String note) {}
}
