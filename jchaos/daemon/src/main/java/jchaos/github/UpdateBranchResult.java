package jchaos.github;

/** The outcome of {@code PUT /pulls/{n}/update-branch}. */
public enum UpdateBranchResult {
    /** GitHub accepted the request and will push a merge commit. */
    ACCEPTED,
    /** The branch conflicts with the base: a {@code fix} job is needed. */
    CONFLICT,
    /** The PR head is no longer the expected head. */
    HEAD_CHANGED
}
