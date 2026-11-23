package jchaos.github;

import java.time.Instant;

/**
 * GitHub's rate limit or secondary rate limit is in force. Callers skip the work until {@code resetAt} and try again on
 * a later tick (architecture 4.4).
 */
public class RateLimitedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final Instant resetAt;

    public RateLimitedException(Instant resetAt) {
        super("GitHub rate limit in force until " + resetAt);
        this.resetAt = resetAt;
    }

    public Instant resetAt() {
        return resetAt;
    }
}
