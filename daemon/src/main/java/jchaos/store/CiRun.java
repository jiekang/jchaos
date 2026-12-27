package jchaos.store;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A row of {@code ci_runs}, the cache of GitHub Actions results used by Merge Gate G3 and G4 (architecture 8.3, 14.1).
 *
 * @param prNumber       the PR (a version-bump PR too). Release branches have no PR and are tracked in {@code sync_state}
 * @param headSha        the PR head the run was looked up by, 40 hex characters
 * @param runId          the GitHub run id, absent while no run was found
 * @param baseSha        the base branch tip contained in the head
 * @param status         the GitHub run status, or {@code not_started} (set by the daemon, T14)
 * @param conclusion     the GitHub run conclusion
 * @param failedJobsJson JSON array of the names of the failed jobs (build, test and others), as GitHub reports them
 * @param observedAt     when the daemon last read the run
 * @param waiverJobId    the {@code ci-assess} job whose verdict was accepted (W1 to W6), empty if no waiver (V2)
 * @param waivedJobsJson JSON array of the failed test job names the waiver covers, empty if no waiver (V2)
 */
public record CiRun(
        int prNumber,
        String headSha,
        OptionalLong runId,
        Optional<String> baseSha,
        Optional<String> status,
        Optional<String> conclusion,
        Optional<String> failedJobsJson,
        Instant observedAt,
        Optional<String> waiverJobId,
        Optional<String> waivedJobsJson) {

    /** A row with no waiver, which is what every observation of a CI run writes. */
    public CiRun(
            int prNumber,
            String headSha,
            OptionalLong runId,
            Optional<String> baseSha,
            Optional<String> status,
            Optional<String> conclusion,
            Optional<String> failedJobsJson,
            Instant observedAt) {
        this(prNumber, headSha, runId, baseSha, status, conclusion, failedJobsJson, observedAt, Optional.empty(),
                Optional.empty());
    }

    /** Daemon-set {@code status} of a head for which no run appeared within {@code ci.start-timeout} (T14). */
    public static final String STATUS_NOT_STARTED = "not_started";
}
