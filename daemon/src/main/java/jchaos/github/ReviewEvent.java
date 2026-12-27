package jchaos.github;

/**
 * The event of a PR review. The daemon always uses {@link #COMMENT} today: GitHub rejects {@link #APPROVE} and
 * {@link #REQUEST_CHANGES} from the author of the PR, and the daemon opens its own PRs (security model 11, single
 * identity). The other values exist so that a second reviewer identity can be added without changing callers. The
 * verdict that counts is the daemon's Merge Gate (G1), not the GitHub review state.
 */
public enum ReviewEvent {
    COMMENT,
    APPROVE,
    REQUEST_CHANGES
}
