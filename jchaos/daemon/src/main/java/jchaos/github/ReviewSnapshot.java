package jchaos.github;

/**
 * A review on a PR, used only to reconcile the reviews the daemon posted itself (architecture 3.4.4). Human reviews are
 * ignored.
 *
 * @param id          the review id
 * @param authorLogin the login that posted it
 * @param commitSha   the head commit the review was posted against
 * @param body        the body (untrusted text)
 */
public record ReviewSnapshot(long id, String authorLogin, String commitSha, String body) {}
