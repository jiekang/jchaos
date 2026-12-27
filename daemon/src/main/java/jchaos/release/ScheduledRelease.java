package jchaos.release;

import java.time.LocalDate;
import jchaos.config.ReleaseScheduleEntry;

/**
 * A schedule entry with its tag name.
 *
 * @param date    the scheduled date; the entry is due from 00:00 UTC on it
 * @param version the scheduled version, {@code 11.0.<update>}
 * @param tag     the release tag name, {@code <repo.tag-prefix>jdk-<version>-ga}
 */
public record ScheduledRelease(LocalDate date, String version, String tag) {

    static ScheduledRelease of(ReleaseScheduleEntry entry, String tagPrefix) {
        return new ScheduledRelease(entry.date(), entry.version(), tagPrefix + "jdk-" + entry.version() + "-ga");
    }
}
