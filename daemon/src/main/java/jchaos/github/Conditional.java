package jchaos.github;

import java.util.Optional;

/**
 * The result of a conditional read ({@code If-None-Match}).
 *
 * @param value the data, or empty when GitHub answered {@code 304 Not Modified} (which costs no rate limit)
 * @param etag  the {@code ETag} to send next time
 */
public record Conditional<T>(Optional<T> value, Optional<String> etag) {

    public boolean modified() {
        return value.isPresent();
    }
}
