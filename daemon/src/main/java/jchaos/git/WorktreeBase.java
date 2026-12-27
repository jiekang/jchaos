package jchaos.git;

/**
 * Where a worktree starts (architecture 9). The daemon refreshes the mirror first, so {@link BaseTip} and
 * {@link Branch} are the current tips.
 */
public sealed interface WorktreeBase {

    /** The tip of {@code origin/<base branch>}: {@code author} and {@code triage} jobs. */
    record BaseTip() implements WorktreeBase {}

    /** The tip of a branch of {@code origin}: {@code fix} and {@code review} jobs use the PR branch. */
    record Branch(String name) implements WorktreeBase {}

    /** A detached head at a commit: {@code release} jobs, at the head of the {@code release/*} branch. */
    record Detached(String sha) implements WorktreeBase {}
}
