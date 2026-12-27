package jchaos.release.bump;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;

class VersionNumbersTest {

    private static final String SAMPLE_FILE = """
            DEFAULT_VERSION_FEATURE=11
            DEFAULT_VERSION_INTERIM=0
            DEFAULT_VERSION_UPDATE=34
            DEFAULT_VERSION_PATCH=0
            DEFAULT_VERSION_DATE=2027-01-19
            """;

    @Test
    void parsesValidVersionNumbersFile() {
        Optional<VersionNumbers> vn = VersionNumbers.parse(SAMPLE_FILE);
        assertThat(vn).isPresent();
        assertThat(vn.get().feature()).isEqualTo("11");
        assertThat(vn.get().interim()).isEqualTo("0");
        assertThat(vn.get().update()).isEqualTo("34");
        assertThat(vn.get().date()).isEqualTo("2027-01-19");
    }

    @Test
    void matchesExistingUpdateAndDate() {
        assertThat(VersionNumbers.matches(SAMPLE_FILE, "34", "2027-01-19")).isTrue();
        assertThat(VersionNumbers.matches(SAMPLE_FILE, "35", "2027-01-19")).isFalse();
        assertThat(VersionNumbers.matches(SAMPLE_FILE, "34", "2027-02-16")).isFalse();
    }

    @Test
    void updatesContentCorrectly() {
        String updated = VersionNumbers.updateContent(SAMPLE_FILE, "35", "2027-02-16");
        Optional<VersionNumbers> vn = VersionNumbers.parse(updated);
        assertThat(vn).isPresent();
        assertThat(vn.get().feature()).isEqualTo("11");
        assertThat(vn.get().interim()).isEqualTo("0");
        assertThat(vn.get().update()).isEqualTo("35");
        assertThat(vn.get().date()).isEqualTo("2027-02-16");
    }

    @Test
    void extractsUpdateFromFullVersion() {
        assertThat(VersionNumbers.extractUpdate("11.0.35")).isEqualTo("35");
        assertThat(VersionNumbers.extractUpdate("11.0.35.1")).isEqualTo("35");
        assertThat(VersionNumbers.extractUpdate("35")).isEqualTo("35");
    }
}
