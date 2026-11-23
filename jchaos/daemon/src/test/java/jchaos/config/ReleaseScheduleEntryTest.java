package jchaos.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReleaseScheduleEntryTest {

    @Test
    void defaultScheduleIsTheTable5_4_1() {
        List<ReleaseScheduleEntry> entries = ReleaseScheduleEntry.parse(ReleaseScheduleEntry.DEFAULT_SCHEDULE);

        assertThat(entries).hasSize(10);
        assertThat(entries.getFirst()).isEqualTo(new ReleaseScheduleEntry(LocalDate.of(2027, 1, 19), "11.0.34"));
        assertThat(entries.getLast()).isEqualTo(new ReleaseScheduleEntry(LocalDate.of(2027, 12, 21), "11.0.45"));
        assertThat(entries).extracting(ReleaseScheduleEntry::version)
                .containsExactly("11.0.34", "11.0.35", "11.0.37", "11.0.38", "11.0.39", "11.0.40", "11.0.41",
                        "11.0.43", "11.0.44", "11.0.45");
        // March and September are the feature release months and have no entry (architecture 5.4.1).
        assertThat(entries).extracting(e -> e.date().getMonthValue()).doesNotContain(3, 9);
        // Every default date is a third Tuesday.
        assertThat(entries).allSatisfy(e -> {
            assertThat(e.date().getDayOfWeek()).isEqualTo(java.time.DayOfWeek.TUESDAY);
            assertThat(e.date().getDayOfMonth()).isBetween(15, 21);
        });
    }

    @Test
    void updateComponentIsTheLastVersionComponent() {
        assertThat(new ReleaseScheduleEntry(LocalDate.of(2027, 1, 19), "11.0.34").update()).isEqualTo(34);
    }

    @Test
    void whitespaceAroundEntriesIsIgnored() {
        assertThat(ReleaseScheduleEntry.parse(" 2027-01-19=11.0.34 , 2027-02-16=11.0.35 ")).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "",
        "   ",
        "2027-01-19",
        "2027-01-19=11.0",
        "2027-01-19=11.0.34,",
        "2027-13-19=11.0.34",
        "2027-02-30=11.0.34",
        "2027-01-19=17.0.34",
        "2027-01-19=11.1.34",
        "2027-01-19=11.0.34-ea",
        "2027-02-16=11.0.35,2027-01-19=11.0.34",
        "2027-01-19=11.0.34,2027-01-19=11.0.35",
        "19-01-2027=11.0.34",
    })
    void malformedOrUnsortedSchedulesAreRejected(String schedule) {
        assertThatThrownBy(() -> ReleaseScheduleEntry.parse(schedule)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullScheduleIsRejected() {
        assertThatThrownBy(() -> ReleaseScheduleEntry.parse(null)).isInstanceOf(IllegalArgumentException.class);
    }
}
