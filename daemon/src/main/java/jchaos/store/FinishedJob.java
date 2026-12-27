package jchaos.store;

import java.time.Instant;
import java.util.Optional;
import jchaos.model.JobKind;

/**
 * The subset of job columns needed by the supervisor's retention sweeps, without {@code result_json}.
 *
 * @param jobId        ULID
 * @param bugId        the candidate's bug id, or the release tag name for a {@code release} job
 * @param kind         job kind
 * @param finishedAt   when the job reached a terminal state
 * @param worktreePath the host path of the job's worktree
 */
public record FinishedJob(
        String jobId,
        String bugId,
        JobKind kind,
        Optional<Instant> finishedAt,
        Optional<String> worktreePath) {}
