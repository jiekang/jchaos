package jchaos.release.bump;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import jchaos.release.BumpState;
import jchaos.release.ReleaseBumpRecord;
import jchaos.release.Schedule;
import jchaos.watch.triggers.T13VersionBumpTrigger;
import org.junit.jupiter.api.Test;

class T13VersionBumpTriggerTest {

    private static final String SCHEDULE_STR = "2027-01-19=11.0.34,2027-02-16=11.0.35";
    private static final Schedule SCHEDULE = Schedule.of(SCHEDULE_STR, "", Optional.empty());
    private static final String V34_CONTENT = """
            DEFAULT_VERSION_FEATURE=11
            DEFAULT_VERSION_INTERIM=0
            DEFAULT_VERSION_UPDATE=34
            DEFAULT_VERSION_PATCH=0
            DEFAULT_VERSION_DATE=2027-01-19
            """;

    @Test
    void noActionWhenTreeAlreadyCarriesVersion() {
        Instant now = Instant.parse("2027-01-18T10:00:00Z"); // 1 day before 2027-01-19
        T13VersionBumpTrigger.Decision decision = T13VersionBumpTrigger.evaluate(
                now,
                1,
                SCHEDULE,
                tag -> false,
                tag -> Optional.empty(),
                Optional.of(V34_CONTENT)
        );

        assertThat(decision.action()).isEqualTo(T13VersionBumpTrigger.Action.NO_ACTION);
    }

    @Test
    void opensBumpPrWhenWindowOpenAndVersionDiffers() {
        // Next unreleased is 11.0.35 (due 2027-02-16). 1 day before is 2027-02-15.
        // Release 11.0.34 is recorded.
        Instant now = Instant.parse("2027-02-15T01:00:00Z");
        T13VersionBumpTrigger.Decision decision = T13VersionBumpTrigger.evaluate(
                now,
                1,
                SCHEDULE,
                tag -> tag.equals("jdk-11.0.34-ga"),
                tag -> Optional.empty(),
                Optional.of(V34_CONTENT)
        );

        assertThat(decision.action()).isEqualTo(T13VersionBumpTrigger.Action.OPEN_BUMP_PR);
        assertThat(decision.branchName()).contains("release-prep/11.0.35");
        assertThat(decision.prTitle()).contains("Release prep: 11.0.35");
        assertThat(decision.newContent()).isPresent();
        assertThat(decision.newContent().get()).contains("DEFAULT_VERSION_UPDATE=35").contains("DEFAULT_VERSION_DATE=2027-02-16");
    }

    @Test
    void reopensAfterConflictOnDashTwoBranch() {
        Instant now = Instant.parse("2027-02-15T01:00:00Z");
        ReleaseBumpRecord closedRecord = new ReleaseBumpRecord(BumpState.CLOSED, "release-prep/11.0.35", 101, "sha-base");

        T13VersionBumpTrigger.Decision decision = T13VersionBumpTrigger.evaluate(
                now,
                1,
                SCHEDULE,
                tag -> tag.equals("jdk-11.0.34-ga"),
                tag -> Optional.of(closedRecord),
                Optional.of(V34_CONTENT)
        );

        assertThat(decision.action()).isEqualTo(T13VersionBumpTrigger.Action.REOPEN_AFTER_CONFLICT);
        assertThat(decision.branchName()).contains("release-prep/11.0.35-2");
    }
}
