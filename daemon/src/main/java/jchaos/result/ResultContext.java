package jchaos.result;

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.model.JobKind;

/**
 * What the daemon knows about the job that produced a {@code result.json}, for the checks that the schema cannot
 * express (architecture 14.3).
 *
 * @param kind             the job's kind
 * @param bugId            the job's bug
 * @param worktreeHead     the {@code HEAD} of the job's worktree after the container exited, if it was read
 * @param ciRetriggersLeft the {@code ci_retriggers_left} that was written to the job's {@code job.json} ({@code fix}
 *                         only); absent counts as 0
 * @param upstream         the upstream repository, for the prerequisite commits
 */
public record ResultContext(
        JobKind kind, String bugId, Optional<String> worktreeHead, OptionalInt ciRetriggersLeft, UpstreamCommits upstream) {

    public ResultContext {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(bugId, "bugId");
        Objects.requireNonNull(upstream, "upstream");
    }
}
