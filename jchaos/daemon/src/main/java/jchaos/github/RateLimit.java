package jchaos.github;

import java.time.Instant;

/**
 * The core rate limit of the token.
 *
 * @param limit     requests per hour
 * @param remaining requests left in the window
 * @param resetAt   when the window reopens
 */
public record RateLimit(int limit, int remaining, Instant resetAt) {}
