package jchaos.store;

import java.time.Instant;
import java.util.Optional;

/**
 * A row of the append-only {@code events} audit trail (architecture 14.1, 14.5).
 *
 * @param id         autoincrement id, strictly increasing
 * @param ts         when the event was written
 * @param bugId      the candidate, or the release tag for release events
 * @param jobId      the job, if any
 * @param type       one of {@link EventTypes}
 * @param detailJson a JSON object with at least the fields listed for the type in 14.5
 */
public record Event(
        long id, Instant ts, Optional<String> bugId, Optional<String> jobId, String type, Optional<String> detailJson) {}
