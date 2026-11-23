package jchaos.github;

import java.util.Optional;

/**
 * The subject of a Gateway write, so that the {@code intent} and {@code intent_done} events the Gateway records are
 * attached to the right candidate (or release tag) and job.
 */
public record OpContext(Optional<String> bugId, Optional<String> jobId) {

    public static OpContext none() {
        return new OpContext(Optional.empty(), Optional.empty());
    }

    public static OpContext bug(String bugId) {
        return new OpContext(Optional.of(bugId), Optional.empty());
    }

    public static OpContext job(String bugId, String jobId) {
        return new OpContext(Optional.of(bugId), Optional.of(jobId));
    }
}
