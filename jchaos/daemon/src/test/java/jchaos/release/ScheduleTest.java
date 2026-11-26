package jchaos.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import jchaos.config.ReleaseScheduleEntry;
import org.junit.jupiter.api.Test;

/** The due rule of architecture 5.4.1. */
class ScheduleTest {

    private static final Schedule DEFAULT = Schedule.of(ReleaseScheduleEntry.DEFAULT_SCHEDULE, "", Optional.empty());
    private static final Predicate<String> NOTHING_RECORDED = tag -> false;

    private static Schedule.Decision at(String instant) {
        return DEFAULT.evaluate(Instant.parse(instant), NOTHING_RECORDED);
    }

    private static List<String> tags(List<ScheduledRelease> releases) {
        return releases.stream().map(ScheduledRelease::tag).toList();
    }

    @Test
    void tagNamesFollowTheVersion() {
        assertThat(tags(DEFAULT.entries())).startsWith("jdk-11.0.34-ga", "jdk-11.0.35-ga", "jdk-11.0.37-ga");
        assertThat(DEFAULT.entries()).hasSize(10);
    }

    @Test
    void thePrefixIsPrependedToTheTagName() {
        Schedule prefixed = Schedule.of("2027-01-19=11.0.34", "test-", Optional.empty());

        assertThat(prefixed.entries().get(0).tag()).isEqualTo("test-jdk-11.0.34-ga");
    }

    @Test
    void nothingIsDueBeforeTheFirstDate() {
        Schedule.Decision decision = at("2027-01-18T23:59:59Z");

        assertThat(decision.release()).isEmpty();
        assertThat(decision.missed()).isEmpty();
    }

    @Test
    void anEntryIsDueFromMidnightUtc() {
        Schedule.Decision decision = at("2027-01-19T00:00:00Z");

        assertThat(decision.release()).hasValueSatisfying(r -> {
            assertThat(r.tag()).isEqualTo("jdk-11.0.34-ga");
            assertThat(r.version()).isEqualTo("11.0.34");
            assertThat(r.date()).isEqualTo(LocalDate.parse("2027-01-19"));
        });
        assertThat(decision.missed()).isEmpty();
    }

    @Test
    void theDateIsUtcNotLocal() {
        // 23:30 on 2027-01-18 in UTC-5 is 04:30 on 2027-01-19 UTC: due. 2027-01-18T23:30Z is not.
        assertThat(at("2027-01-19T04:30:00Z").release()).isPresent();
        assertThat(at("2027-01-18T23:30:00Z").release()).isEmpty();
    }

    @Test
    void anEntryStaysDueUntilItIsRecordedAndThenNothingIsDone() {
        Instant later = Instant.parse("2027-01-25T10:00:00Z");

        assertThat(DEFAULT.evaluate(later, NOTHING_RECORDED).release()).isPresent();

        Schedule.Decision recorded = DEFAULT.evaluate(later, Set.of("jdk-11.0.34-ga")::contains);
        assertThat(recorded.release()).isEmpty();
        assertThat(recorded.missed()).isEmpty();
    }

    @Test
    void onlyTheLatestOfSeveralDueEntriesIsReleasedAndTheEarlierOnesAreMissed() {
        Schedule.Decision decision = at("2027-05-20T00:00:00Z");

        assertThat(decision.release()).hasValueSatisfying(r -> assertThat(r.tag()).isEqualTo("jdk-11.0.38-ga"));
        assertThat(tags(decision.missed())).containsExactly("jdk-11.0.34-ga", "jdk-11.0.35-ga", "jdk-11.0.37-ga");
    }

    @Test
    void anEarlierDueEntryThatHasARecordIsNotMissedAgain() {
        Predicate<String> recorded = Set.of("jdk-11.0.34-ga", "jdk-11.0.35-ga")::contains;

        Schedule.Decision decision = DEFAULT.evaluate(Instant.parse("2027-05-20T00:00:00Z"), recorded);

        assertThat(decision.release()).hasValueSatisfying(r -> assertThat(r.tag()).isEqualTo("jdk-11.0.38-ga"));
        assertThat(tags(decision.missed())).containsExactly("jdk-11.0.37-ga");
    }

    @Test
    void whenTheLatestDueEntryIsAlreadyRecordedEarlierUnrecordedOnesAreStillSuperseded() {
        Predicate<String> recorded = Set.of("jdk-11.0.38-ga")::contains;

        Schedule.Decision decision = DEFAULT.evaluate(Instant.parse("2027-05-20T00:00:00Z"), recorded);

        assertThat(decision.release()).isEmpty();
        assertThat(tags(decision.missed())).containsExactly("jdk-11.0.34-ga", "jdk-11.0.35-ga", "jdk-11.0.37-ga");
    }

    @Test
    void entriesBeforeScanSinceAreIgnoredAndNotMissed() {
        Schedule since = Schedule.of(
                ReleaseScheduleEntry.DEFAULT_SCHEDULE, "", Optional.of(LocalDate.parse("2027-02-16")));

        Schedule.Decision decision = since.evaluate(Instant.parse("2027-04-20T00:00:00Z"), NOTHING_RECORDED);

        assertThat(decision.release()).hasValueSatisfying(r -> assertThat(r.tag()).isEqualTo("jdk-11.0.37-ga"));
        assertThat(tags(decision.missed())).containsExactly("jdk-11.0.35-ga");
    }

    @Test
    void anEntryOnTheScanSinceDateIsConsidered() {
        Schedule since = Schedule.of(
                ReleaseScheduleEntry.DEFAULT_SCHEDULE, "", Optional.of(LocalDate.parse("2027-01-19")));

        assertThat(since.evaluate(Instant.parse("2027-01-19T00:00:00Z"), NOTHING_RECORDED).release()).isPresent();
    }

    @Test
    void allEntriesBeforeScanSinceMeansNothingToDo() {
        Schedule since = Schedule.of(
                ReleaseScheduleEntry.DEFAULT_SCHEDULE, "", Optional.of(LocalDate.parse("2028-01-01")));

        Schedule.Decision decision = since.evaluate(Instant.parse("2027-12-31T00:00:00Z"), NOTHING_RECORDED);

        assertThat(decision.release()).isEmpty();
        assertThat(decision.missed()).isEmpty();
    }

    @Test
    void nothingIsReleasedAfterTheLastEntryHasBeenRecorded() {
        Predicate<String> recorded = Set.of("jdk-11.0.45-ga")::contains;

        Schedule.Decision decision = DEFAULT.evaluate(Instant.parse("2030-01-01T00:00:00Z"), recorded);

        assertThat(decision.release()).isEmpty();
        // the earlier entries were never recorded, so they are still superseded
        assertThat(decision.missed()).hasSize(9);
    }

    @Test
    void aMalformedScheduleIsRejected() {
        assertThatThrownBy(() -> Schedule.of("", "", Optional.empty())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Schedule.of("2027-02-16=11.0.35,2027-01-19=11.0.34", "", Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ascending");
        assertThatThrownBy(() -> Schedule.of("2027-01-19=17.0.1", "", Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
