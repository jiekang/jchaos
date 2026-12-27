package jchaos.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Map;
import jchaos.fakes.TestConfig;
import org.junit.jupiter.api.Test;

/** The warnings about credentials of the mode that is not selected ({@code jchaos.github.auth}). */
class JchaosConfigValidatorTest {

    private static final Path HOME = Path.of("/var/jchaos");

    private static JchaosConfig config(String auth) {
        return TestConfig.of(HOME, Map.of("jchaos.github.auth", auth));
    }

    @Test
    void patModeWithOnlyThePatHasNoWarning() {
        assertThat(JchaosConfigValidator.warnings(config("pat"), Map.of("GITHUB_API_KEY", "ghp_x", "BOB_API_KEY", "b")))
                .isEmpty();
    }

    @Test
    void appModeWithOnlyTheAppVariablesHasNoWarning() {
        Map<String, String> env = Map.of(
                "GITHUB_APP_CLIENT_ID", "Iv1.abc",
                "GITHUB_APP_PRIVATE_KEY_FILE", "/home/jchaos/.config/jchaos/github-app.pem",
                "BOB_API_KEY", "b");

        assertThat(JchaosConfigValidator.warnings(config("app"), env)).isEmpty();
    }

    @Test
    void appModeWarnsThatTheGithubApiKeyIsIgnored() {
        Map<String, String> env = Map.of("GITHUB_API_KEY", "ghp_SECRET_VALUE", "GITHUB_APP_CLIENT_ID", "Iv1.abc");

        assertThat(JchaosConfigValidator.warnings(config("app"), env))
                .containsExactly("GITHUB_API_KEY is set but jchaos.github.auth=app; it is ignored");
    }

    @Test
    void patModeWarnsThatTheAppVariablesAreIgnoredAndNamesThemOnly() {
        Map<String, String> env = Map.of(
                "GITHUB_API_KEY", "ghp_x",
                "GITHUB_APP_CLIENT_ID", "Iv1.SECRET",
                "GITHUB_APP_INSTALLATION_ID", "4242");

        assertThat(JchaosConfigValidator.warnings(config("pat"), env)).singleElement().satisfies(w -> {
            assertThat(w).contains("GITHUB_APP_CLIENT_ID", "GITHUB_APP_INSTALLATION_ID")
                    .contains("jchaos.github.auth=pat")
                    .doesNotContain("GITHUB_APP_PRIVATE_KEY_FILE")
                    .doesNotContain("SECRET")
                    .doesNotContain("4242");
        });
    }

    @Test
    void blankVariablesAreNotCountedAsSet() {
        assertThat(JchaosConfigValidator.warnings(config("app"), Map.of("GITHUB_API_KEY", " "))).isEmpty();
        assertThat(JchaosConfigValidator.warnings(config("pat"), Map.of("GITHUB_APP_CLIENT_ID", ""))).isEmpty();
    }

    @Test
    void theWarningsWithoutAnEnvironmentIgnoreTheCredentials() {
        assertThat(JchaosConfigValidator.warnings(config("app"))).isEmpty();
    }

    @Test
    void credentialWarningsAreAddedToTheWaiverWarning() {
        JchaosConfig config = TestConfig.of(HOME, Map.of(
                "jchaos.github.auth", "app", "jchaos.ci.waiver.min-confidence", "MEDIUM"));

        assertThat(JchaosConfigValidator.warnings(config, Map.of("GITHUB_API_KEY", "ghp_x"))).hasSize(2);
    }
}
