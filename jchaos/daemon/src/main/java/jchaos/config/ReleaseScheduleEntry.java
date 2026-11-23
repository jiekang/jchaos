package jchaos.config;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One entry of {@code jchaos.release.schedule} (architecture 5.4.1): a release date and the version released on it.
 * The date is the day (host local time, 00:00) from which the release is due. Parsing is strict, because a bad list
 * must fail startup (architecture 10.1). The due rule, {@code missed} entries and everything clock related belong to
 * the {@code jchaos.release} package (WP5.1) and consume this record.
 *
 * @param date    the scheduled date, for example {@code 2027-01-19}
 * @param version the scheduled version, always {@code 11.0.<update>}
 */
public record ReleaseScheduleEntry(LocalDate date, String version) {

    /** Feature component that every scheduled version must carry. */
    public static final int FEATURE = 11;

    /** Interim component that every scheduled version must carry. */
    public static final int INTERIM = 0;

    /** The 2027 table of architecture section 5.4.1. */
    public static final String DEFAULT_SCHEDULE = "2027-01-19=11.0.34,2027-02-16=11.0.35,2027-04-20=11.0.37,"
            + "2027-05-18=11.0.38,2027-06-15=11.0.39,2027-07-20=11.0.40,2027-08-17=11.0.41,"
            + "2027-10-19=11.0.43,2027-11-16=11.0.44,2027-12-21=11.0.45";

    private static final Pattern ENTRY = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})=(\\d+)\\.(\\d+)\\.(\\d+)");

    /** The update component of the version, the value of {@code DEFAULT_VERSION_UPDATE}. */
    public int update() {
        return Integer.parseInt(version.substring(version.lastIndexOf('.') + 1));
    }

    /**
     * Parses and validates a schedule. The list must be non-empty, every entry must be {@code <date>=<version>}, dates
     * must be strictly ascending, and every version must be {@code 11.0.<update>}.
     *
     * @throws IllegalArgumentException describing the first problem found
     */
    public static List<ReleaseScheduleEntry> parse(String schedule) {
        if (schedule == null || schedule.isBlank()) {
            throw new IllegalArgumentException("release.schedule is empty");
        }
        List<ReleaseScheduleEntry> entries = new ArrayList<>();
        for (String raw : schedule.split(",", -1)) {
            String text = raw.strip();
            Matcher m = ENTRY.matcher(text);
            if (!m.matches()) {
                throw new IllegalArgumentException("release.schedule entry is not <date>=<version>: '" + text + "'");
            }
            LocalDate date;
            try {
                date = LocalDate.parse(m.group(1));
            } catch (DateTimeException e) {
                throw new IllegalArgumentException("release.schedule entry has an invalid date: '" + text + "'");
            }
            if (Integer.parseInt(m.group(2)) != FEATURE || Integer.parseInt(m.group(3)) != INTERIM) {
                throw new IllegalArgumentException(
                        "release.schedule version must be " + FEATURE + "." + INTERIM + ".<update>: '" + text + "'");
            }
            if (!entries.isEmpty() && !date.isAfter(entries.getLast().date())) {
                throw new IllegalArgumentException("release.schedule is not in ascending date order at '" + text + "'");
            }
            entries.add(new ReleaseScheduleEntry(date, m.group(2) + "." + m.group(3) + "." + m.group(4)));
        }
        return List.copyOf(entries);
    }
}
