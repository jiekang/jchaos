package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CiJobNamesTest {

    @Test
    void classifiesPlainJobNames() {
        assertThat(CiJobNames.isTest("test-linux-x64")).isTrue();
        assertThat(CiJobNames.isBuild("build-linux-x64")).isTrue();
        assertThat(CiJobNames.isTest("build-linux-x64")).isFalse();
        assertThat(CiJobNames.isBuild("test-linux-x64")).isFalse();
    }

    @Test
    void classifiesReusableWorkflowJobNames() {
        assertThat(CiJobNames.isTest("macos-x64 / test (hs/tier1 serviceability)")).isTrue();
        assertThat(CiJobNames.isBuild("macos-x64 / test (hs/tier1 serviceability)")).isFalse();
        assertThat(CiJobNames.isBuild("macos-x64 / build (debug)")).isTrue();
        assertThat(CiJobNames.isBuild("linux-x64 / build")).isTrue();
        assertThat(CiJobNames.isTest("macos-x64 / build (debug)")).isFalse();
    }

    @Test
    void otherJobsAreNeither() {
        assertThat(CiJobNames.isTest("Prepare the run")).isFalse();
        assertThat(CiJobNames.isBuild("Prepare the run")).isFalse();
        assertThat(CiJobNames.isTest("linux-x64 / testing")).isFalse();
    }
}
