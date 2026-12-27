package jchaos.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class JobKindTest {

    @Test
    void ciAssessIsHyphenatedOnTheWireAndTheOtherKindsAreTheirLowerCaseName() {
        assertThat(JobKind.CI_ASSESS.wire()).isEqualTo("ci-assess");
        for (JobKind kind : JobKind.values()) {
            if (kind != JobKind.CI_ASSESS) {
                assertThat(kind.wire()).isEqualTo(kind.name().toLowerCase());
            }
        }
    }

    @Test
    void everyWireValueRoundTrips() {
        for (JobKind kind : JobKind.values()) {
            assertThat(JobKind.fromWire(kind.wire())).isEqualTo(kind);
        }
    }

    @Test
    void theUnderscoreFormIsNotAWireValue() {
        assertThatThrownBy(() -> JobKind.fromWire("ci_assess")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JobKind.fromWire("CI_ASSESS")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aCiAssessJobRunsTheAgent() {
        assertThat(JobKind.CI_ASSESS.usesAgent()).isTrue();
    }
}
