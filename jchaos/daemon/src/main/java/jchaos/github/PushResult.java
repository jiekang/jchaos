package jchaos.github;

/** The outcome of a push by the Gateway. */
public enum PushResult {
    /** The ref was created or advanced. */
    PUSHED,
    /** The ref exists already at the requested commit: adopt it. */
    ALREADY_PRESENT,
    /** The ref exists at a different commit that is not an ancestor of the requested one. Nothing was changed. */
    REMOTE_DIFFERS
}
