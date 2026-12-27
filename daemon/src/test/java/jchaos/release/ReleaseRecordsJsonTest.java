package jchaos.release;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** The JSON shapes of the {@code release:<tag>} and {@code release_bump:<tag>} keys (data-formats 14.2). */
class ReleaseRecordsJsonTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void releaseRecordUsesTheSnakeCaseFieldsAndOmitsAbsentValues() throws Exception {
        ReleaseRecord cut = new ReleaseRecord(ReleaseState.CUT, "release/jdk-11.0.34-ga-1a2b3c4d5e6f", "1a2b3c4d5e6f0000", null, null, null);

        assertThat(JSON.writeValueAsString(cut))
                .isEqualTo("{\"state\":\"cut\",\"release_branch\":\"release/jdk-11.0.34-ga-1a2b3c4d5e6f\","
                        + "\"base_sha\":\"1a2b3c4d5e6f0000\"}");
    }

    @Test
    void releaseRecordRoundTripsEveryField() throws Exception {
        ReleaseRecord failed =
                new ReleaseRecord(ReleaseState.VERIFICATION_FAILED, "release/t-1", "abc", 42L, "jdk-11.0.34-ga", "VERSION_MISMATCH");

        String json = JSON.writeValueAsString(failed);

        assertThat(json).contains("\"state\":\"verification_failed\"").contains("\"ci_run_id\":42").contains("\"reason\":\"VERSION_MISMATCH\"");
        assertThat(JSON.readValue(json, ReleaseRecord.class)).isEqualTo(failed);
    }

    @Test
    void aMissedRecordHasOnlyTheState() throws Exception {
        assertThat(JSON.writeValueAsString(new ReleaseRecord(ReleaseState.MISSED, null, null, null, null, null)))
                .isEqualTo("{\"state\":\"missed\"}");
    }

    @Test
    void bumpRecordUsesTheSnakeCaseFields() throws Exception {
        ReleaseBumpRecord bump = new ReleaseBumpRecord(BumpState.OPENED, "release-prep/11.0.35", 7, "deadbeef");

        String json = JSON.writeValueAsString(bump);

        assertThat(json)
                .isEqualTo("{\"state\":\"opened\",\"bump_branch\":\"release-prep/11.0.35\",\"bump_pr\":7,\"base_sha\":\"deadbeef\"}");
        assertThat(JSON.readValue(json, ReleaseBumpRecord.class)).isEqualTo(bump);
    }
}
