package jchaos.store;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * An event to append. The store assigns {@code id} and {@code ts} and serialises {@code detail} as a JSON object in
 * insertion order. Details must never contain secrets (security rules, architecture 11, 12). The type is one of
 * {@link EventTypes}.
 *
 * @param type   the event type
 * @param bugId  the candidate, or the release tag for release events
 * @param jobId  the job, if any
 * @param detail the {@code detail_json} fields
 */
public record NewEvent(String type, Optional<String> bugId, Optional<String> jobId, Map<String, Object> detail) {

    public NewEvent {
        detail = Collections.unmodifiableMap(new LinkedHashMap<>(detail));
    }

    /** An event with no subject and no detail. */
    public static NewEvent of(String type) {
        return new NewEvent(type, Optional.empty(), Optional.empty(), Map.of());
    }

    public NewEvent bug(String bugId) {
        return new NewEvent(type, Optional.of(bugId), jobId, detail);
    }

    public NewEvent job(String jobId) {
        return new NewEvent(type, bugId, Optional.of(jobId), detail);
    }

    /** A copy with one more detail field. */
    public NewEvent with(String key, Object value) {
        Map<String, Object> copy = new LinkedHashMap<>(detail);
        copy.put(key, value);
        return new NewEvent(type, bugId, jobId, copy);
    }
}
