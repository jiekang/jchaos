package jchaos.github;

import java.time.Instant;
import java.util.Optional;

/**
 * A GitHub Actions workflow run (architecture 8.3). Looked up by {@code head_sha} and {@code event=push}, because the
 * workflow has no {@code pull_request} trigger.
 *
 * @param runId      the run id
 * @param name       the workflow name, for example {@code OpenJDK GHA Sanity Checks}
 * @param headSha    the commit the run is for
 * @param headBranch the branch of the push
 * @param status     {@code queued}, {@code in_progress} or {@code completed}
 * @param conclusion the conclusion once completed
 * @param createdAt  when the run was created
 */
public record WorkflowRun(
        long runId,
        String name,
        String headSha,
        String headBranch,
        String status,
        Optional<String> conclusion,
        Instant createdAt) {

    public boolean completed() {
        return "completed".equals(status);
    }
}
