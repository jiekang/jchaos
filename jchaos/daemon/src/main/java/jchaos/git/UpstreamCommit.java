package jchaos.git;

import java.time.Instant;

/**
 * A commit of the upstream {@code openjdk/jdk} {@code master} first-parent history.
 *
 * @param sha            the full commit id
 * @param subject        the first line of the message, for example {@code 8212345: Fix the thing}
 * @param committerDate  the committer date
 */
public record UpstreamCommit(String sha, String subject, Instant committerDate) {}
