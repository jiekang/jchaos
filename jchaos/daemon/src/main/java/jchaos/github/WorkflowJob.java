package jchaos.github;

import java.util.Optional;

/**
 * A job of a workflow run. The gate reads build jobs for G3 and test jobs for G4, as classified by {@link CiJobNames}.
 *
 * @param jobId      the job id, for {@link GitHubGateway#jobLog}
 * @param name       the job name
 * @param status     {@code queued}, {@code in_progress} or {@code completed}
 * @param conclusion the conclusion once completed
 */
public record WorkflowJob(long jobId, String name, String status, Optional<String> conclusion) {

    public boolean completed() {
        return "completed".equals(status);
    }

    public boolean succeeded() {
        return completed() && conclusion.filter("success"::equals).isPresent();
    }
}
