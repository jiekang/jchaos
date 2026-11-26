package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ProcessSpecTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    @Test
    void requiresAPositiveTimeout() {
        assertThatThrownBy(() -> ProcessSpec.of(Duration.ZERO, "git", "status"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ProcessSpec.of(Duration.ofSeconds(-1), "git", "status"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiresACommand() {
        assertThatThrownBy(() -> ProcessSpec.of(TIMEOUT)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void secretNamesMustBeInTheEnvironment() {
        assertThatThrownBy(() -> new ProcessSpec(
                        java.util.List.of("git"),
                        Optional.empty(),
                        Map.of(),
                        Set.of("TOKEN"),
                        Optional.empty(),
                        TIMEOUT,
                        10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void describeNeverShowsEnvironmentValues() {
        ProcessSpec spec = ProcessSpec.of(TIMEOUT, "git", "push", "origin").withSecretEnv("TOKEN", "s3cr3t");

        assertThat(spec.describe()).isEqualTo("git push origin").doesNotContain("s3cr3t");
        assertThat(spec.secretEnvNames()).containsExactly("TOKEN");
        assertThat(spec.env()).containsEntry("TOKEN", "s3cr3t");
    }

    @Test
    void toStringShowsNamesNeverValuesOrStdin() {
        ProcessSpec spec = ProcessSpec.of(TIMEOUT, "git", "push", "origin")
                .withSecretEnv("GITHUB_API_KEY", "s3cr3t-value")
                .withEnv("GIT_AUTHOR_NAME", "plain-value")
                .withStdin("stdin-secret");

        String text = spec.toString();

        assertThat(text)
                .contains("git push origin", "GITHUB_API_KEY", "GIT_AUTHOR_NAME")
                .doesNotContain("s3cr3t-value", "plain-value", "stdin-secret");
    }

    @Test
    void runCheckedThrowsOnNonZeroExitAndOnTimeout() {
        ProcessRunner failing = spec -> new ProcessResult(2, "", "boom", false, false, Duration.ZERO);
        ProcessRunner timedOut = spec -> new ProcessResult(-1, "", "", true, false, TIMEOUT);
        ProcessRunner ok = spec -> new ProcessResult(0, "out", "", false, false, Duration.ZERO);
        ProcessSpec spec = ProcessSpec.of(TIMEOUT, "git", "status");

        assertThatThrownBy(() -> failing.runChecked(spec))
                .isInstanceOf(ProcessException.class)
                .hasMessage("exit 2: git status");
        assertThatThrownBy(() -> timedOut.runChecked(spec))
                .isInstanceOf(ProcessException.class)
                .hasMessageStartingWith("timed out after PT5S");
        assertThat(ok.runChecked(spec).stdout()).isEqualTo("out");
    }
}
