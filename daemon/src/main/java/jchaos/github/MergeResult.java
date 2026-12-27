package jchaos.github;

import java.util.Optional;

/**
 * The result of a squash merge.
 *
 * @param status         what happened
 * @param mergeCommitSha the squash commit when {@link Status#MERGED}
 */
public record MergeResult(Status status, Optional<String> mergeCommitSha) {

    /** The outcomes the caller must tell apart (architecture 8.3, G5). */
    public enum Status {
        MERGED,
        /** The PR head is no longer the expected head: re-evaluate the gates. */
        HEAD_CHANGED,
        /** GitHub refuses the merge, for example because of a conflict. */
        NOT_MERGEABLE
    }
}
