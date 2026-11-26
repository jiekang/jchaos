package jchaos.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

/** The fail-fast credential check of the daemon's boot (architecture 10.2, 11). */
class EnvSecretsTest {

    private static final String GITHUB = "ghp_0123456789abcdefghij";
    private static final String BOB = "bob-key-value-1234";

    @Test
    void validKeysPass() {
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", GITHUB, "BOB_API_KEY", BOB));

        assertThatCode(secrets::requireValid).doesNotThrowAnyException();
        assertThat(secrets.githubApiKey()).isEqualTo(GITHUB);
        assertThat(secrets.bobApiKey()).isEqualTo(BOB);
    }

    @Test
    void missingKeysAreNamedTogether() {
        EnvSecrets secrets = new EnvSecrets(Map.of());

        assertThatThrownBy(secrets::requireValid)
                .isInstanceOf(EnvSecrets.InvalidSecretsException.class)
                .hasMessageContaining("GITHUB_API_KEY is not set")
                .hasMessageContaining("BOB_API_KEY is not set");
    }

    @Test
    void blankKeyIsMissing() {
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", "   ", "BOB_API_KEY", BOB));

        assertThatThrownBy(secrets::requireValid).hasMessage("GITHUB_API_KEY is not set");
        assertThatThrownBy(secrets::githubApiKey).isInstanceOf(EnvSecrets.InvalidSecretsException.class);
    }

    @Test
    void keyWithWhitespaceOrControlCharactersIsMalformedAndNeverEchoed() {
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_abc def_SECRET", "BOB_API_KEY", BOB + "\n"));

        assertThatThrownBy(secrets::requireValid)
                .hasMessageContaining("GITHUB_API_KEY contains whitespace")
                .hasMessageContaining("BOB_API_KEY contains whitespace")
                .hasMessageNotContaining("SECRET")
                .hasMessageNotContaining(BOB);
    }

    @Test
    void toStringShowsOnlyWhetherTheKeysAreSet() {
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", GITHUB));

        assertThat(secrets.toString())
                .isEqualTo("EnvSecrets[GITHUB_API_KEY=set, BOB_API_KEY=missing]")
                .doesNotContain(GITHUB);
    }
}
