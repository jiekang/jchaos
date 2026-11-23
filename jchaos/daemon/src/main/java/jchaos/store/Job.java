package jchaos.store;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.model.JobKind;
import jchaos.model.JobState;

/**
 * A row of {@code jobs} (architecture 14.1).
 *
 * @param jobId              ULID
 * @param bugId              the candidate's bug id, or the release tag name for a {@code release} job
 * @param kind               job kind
 * @param triggerFingerprint what made the condition true, unique with {@code (bugId, kind)} (trigger table of 5.2)
 * @param state              job state
 * @param attempt            1-based attempt counter
 * @param containerId        the Podman container while {@code RUNNING}
 * @param worktreePath       the host path of the job's worktree
 * @param leaseUntil         renewed by the supervisor tick (architecture 3.4.5)
 * @param notBefore          persisted retry backoff
 * @param createdAt          row creation time
 * @param startedAt          when the current or last attempt started
 * @param finishedAt         when the job reached a terminal state
 * @param exitCode           the container exit code
 * @param failureReason      for example {@code OOM_KILLED}, {@code TIMEOUT}, {@code LIMIT_REACHED}
 * @param resultJson         the accepted {@code result.json}
 */
public record Job(
        String jobId,
        String bugId,
        JobKind kind,
        String triggerFingerprint,
        JobState state,
        int attempt,
        Optional<String> containerId,
        Optional<String> worktreePath,
        Optional<Instant> leaseUntil,
        Optional<Instant> notBefore,
        Instant createdAt,
        Optional<Instant> startedAt,
        Optional<Instant> finishedAt,
        OptionalInt exitCode,
        Optional<String> failureReason,
        Optional<String> resultJson) {}
