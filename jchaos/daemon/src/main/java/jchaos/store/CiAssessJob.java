package jchaos.store;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import jchaos.model.JobKind;

/**
 * The {@code ci-assess} job of trigger T15 (architecture 5.2, 8.3.1): what it is for, how it is queued, and how its
 * target is read back from the row. The trigger itself (when to queue one) is the watcher's, which calls
 * {@link #enqueue} inside its own {@code StateStore} transaction.
 *
 * <p>The fingerprint of the job is {@code pr_number:head_sha:run_id}, so one PR head and one CI run get at most one
 * job (the unique key {@code (bug_id, kind, trigger_fingerprint)}), and the launch planner reads the target from the
 * fingerprint of the row. The launch then records the three values in the {@code job_started} event, which is what the
 * reap and the waiver check trust ({@code ContainerSupervisor}).
 */
public final class CiAssessJob {

    private static final Pattern FINGERPRINT = Pattern.compile("([0-9]+):([0-9a-f]{40}):([0-9]+)");

    /** The {@code job_queued} {@code reason} of a {@code ci-assess} job. */
    public static final String QUEUED_REASON = "ci_tests_failed";

    /**
     * What a {@code ci-assess} job assesses.
     *
     * @param prNumber the PR
     * @param headSha  the approved PR head the run belongs to, 40 hex characters
     * @param runId    the GitHub Actions run that failed
     */
    public record Target(int prNumber, String headSha, long runId) {

        public Target {
            if (prNumber < 1 || runId < 1 || !headSha.matches("[0-9a-f]{40}")) {
                throw new IllegalArgumentException("not a PR number, head SHA and run id");
            }
        }

        /** {@code pr_number:head_sha:run_id}, the {@code trigger_fingerprint} of the job. */
        public String fingerprint() {
            return prNumber + ":" + headSha + ":" + runId;
        }
    }

    private CiAssessJob() {}

    /** The new {@code QUEUED} job row for {@code target}, attempt 1. */
    public static NewJob newJob(String jobId, String bugId, Target target) {
        return new NewJob(jobId, bugId, JobKind.CI_ASSESS, target.fingerprint(), 1);
    }

    /**
     * Inserts the job and, if it was inserted, appends its {@code job_queued} event ({@code kind}, {@code attempt},
     * {@code reason}, {@code pr_number}, {@code head_sha}, {@code ci_run_id}). Idempotent through the fingerprint and
     * the one-active-job rule, see {@link InsertJobResult}. Call it inside {@code StateStore.run} or {@code write}.
     */
    public static InsertJobResult enqueue(StateWriter writer, String jobId, String bugId, Target target) {
        InsertJobResult result = writer.insertJob(newJob(jobId, bugId, target));
        if (result == InsertJobResult.INSERTED) {
            writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                    .bug(bugId)
                    .job(jobId)
                    .with("kind", JobKind.CI_ASSESS.wire())
                    .with("attempt", 1)
                    .with("reason", QUEUED_REASON)
                    .with("pr_number", target.prNumber())
                    .with("head_sha", target.headSha())
                    .with("ci_run_id", target.runId()));
        }
        return result;
    }

    /** The target of a {@code ci-assess} job, read from its fingerprint. Empty for another kind or a foreign fingerprint. */
    public static Optional<Target> targetOf(Job job) {
        if (job.kind() != JobKind.CI_ASSESS) {
            return Optional.empty();
        }
        Matcher match = FINGERPRINT.matcher(job.triggerFingerprint());
        if (!match.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(
                    new Target(Integer.parseInt(match.group(1)), match.group(2), Long.parseLong(match.group(3))));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
