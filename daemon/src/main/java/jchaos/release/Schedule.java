package jchaos.release;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import jchaos.config.ReleaseScheduleEntry;

/**
 * The release schedule and its due rule (architecture 5.4.1, trigger T9). Pure: the clock and the records of
 * {@code sync_state} come in as arguments, and the result says what to do without doing it.
 *
 * <p>An entry is <em>due</em> from 00:00 UTC on its date. It is considered only if its date is on or after
 * {@code scan.since}, and it is acted on only if no {@code release:<tag>} record exists for it. If several entries are
 * due, only the latest is released, and each earlier due entry without a record is {@code missed}. Entries that are
 * not due yet, or that predate {@code scan.since}, are left alone. Whether the daemon runs in production mode is the
 * caller's decision.
 */
public final class Schedule {

    private final List<ScheduledRelease> entries;
    private final Optional<LocalDate> since;

    private Schedule(List<ScheduledRelease> entries, Optional<LocalDate> since) {
        this.entries = entries;
        this.since = since;
    }

    /**
     * @param schedule  the value of {@code release.schedule}
     * @param tagPrefix {@code repo.tag-prefix}, empty if none; prepended to {@code jdk-<version>-ga}
     * @param since     the effective {@code scan.since} date, the earliest schedule date considered
     * @throws IllegalArgumentException if the schedule is malformed (see {@link ReleaseScheduleEntry#parse})
     */
    public static Schedule of(String schedule, String tagPrefix, Optional<LocalDate> since) {
        List<ScheduledRelease> entries = ReleaseScheduleEntry.parse(schedule).stream()
                .map(entry -> ScheduledRelease.of(entry, tagPrefix))
                .toList();
        return new Schedule(entries, since);
    }

    public List<ScheduledRelease> entries() {
        return entries;
    }

    /**
     * What T9 does at {@code now}.
     *
     * @param recorded whether {@code sync_state} holds a {@code release:<tag>} record for a tag name
     */
    public Decision evaluate(Instant now, Predicate<String> recorded) {
        LocalDate today = now.atZone(ZoneOffset.UTC).toLocalDate();
        List<ScheduledRelease> due = entries.stream()
                .filter(entry -> !entry.date().isAfter(today))
                .filter(entry -> since.isEmpty() || !entry.date().isBefore(since.get()))
                .toList();
        if (due.isEmpty()) {
            return new Decision(Optional.empty(), List.of());
        }
        ScheduledRelease latest = due.getLast();
        List<ScheduledRelease> missed = new ArrayList<>();
        for (ScheduledRelease entry : due.subList(0, due.size() - 1)) {
            if (!recorded.test(entry.tag())) {
                missed.add(entry);
            }
        }
        Optional<ScheduledRelease> release = recorded.test(latest.tag()) ? Optional.empty() : Optional.of(latest);
        return new Decision(release, List.copyOf(missed));
    }

    /**
     * @param release the entry to release now, if any
     * @param missed  the earlier due entries to record as {@code missed} (event {@code release_missed}), oldest first
     */
    public record Decision(Optional<ScheduledRelease> release, List<ScheduledRelease> missed) {}
}
