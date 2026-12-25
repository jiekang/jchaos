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

    private static EnvSecrets app(Map<String, String> extra) {
        Map<String, String> env = new java.util.HashMap<>(Map.of("BOB_API_KEY", BOB));
        env.putAll(extra);
        return new EnvSecrets(env, GithubAuth.APP);
    }

    @Test
    void patModeNeedsOnlyThePatAndTheBobKey() {
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", GITHUB, "BOB_API_KEY", BOB));

        assertThatCode(() -> secrets.requireValid(GithubAuth.PAT)).doesNotThrowAnyException();
        assertThatThrownBy(() -> new EnvSecrets(Map.of("BOB_API_KEY", BOB)).requireValid(GithubAuth.PAT))
                .hasMessage("GITHUB_API_KEY is not set");
    }

    @Test
    void theNoArgumentCheckMeansPatEvenWithTheAppVariablesSet() {
        EnvSecrets secrets = app(Map.of(
                "GITHUB_APP_CLIENT_ID", "Iv1.abc", "GITHUB_APP_PRIVATE_KEY_FILE", "/k.pem"));

        assertThatThrownBy(secrets::requireValid).hasMessage("GITHUB_API_KEY is not set");
    }

    @Test
    void appModePassesWithClientIdAndKeyFileAndTheInstallationIdIsOptional() {
        Map<String, String> required = Map.of("GITHUB_APP_CLIENT_ID", "Iv1.a_b-c", "GITHUB_APP_PRIVATE_KEY_FILE", "/k.pem");

        assertThatCode(() -> app(required).requireValid(GithubAuth.APP)).doesNotThrowAnyException();
        Map<String, String> withInstallation = new java.util.HashMap<>(required);
        withInstallation.put("GITHUB_APP_INSTALLATION_ID", "12345");
        assertThatCode(() -> app(withInstallation).requireValid(GithubAuth.APP)).doesNotThrowAnyException();
        assertThat(app(withInstallation).githubAppInstallationId()).contains("12345");
        assertThat(app(required).githubAppInstallationId()).isEmpty();
        assertThat(app(required).githubAppClientId()).isEqualTo("Iv1.a_b-c");
        assertThat(app(required).githubAppPrivateKeyFile()).isEqualTo(java.nio.file.Path.of("/k.pem"));
    }

    @Test
    void appModeDoesNotNeedThePat() {
        EnvSecrets secrets = app(Map.of("GITHUB_APP_CLIENT_ID", "Iv1.abc", "GITHUB_APP_PRIVATE_KEY_FILE", "/k.pem"));

        assertThatCode(() -> secrets.requireValid(GithubAuth.APP)).doesNotThrowAnyException();
    }

    @Test
    void appModeNamesEveryMissingVariableAndTheBobKey() {
        EnvSecrets secrets = new EnvSecrets(Map.of(), GithubAuth.APP);

        assertThatThrownBy(() -> secrets.requireValid(GithubAuth.APP))
                .isInstanceOf(EnvSecrets.InvalidSecretsException.class)
                .hasMessageContaining("GITHUB_APP_CLIENT_ID is not set")
                .hasMessageContaining("GITHUB_APP_PRIVATE_KEY_FILE is not set")
                .hasMessageContaining("BOB_API_KEY is not set")
                .hasMessageNotContaining("GITHUB_API_KEY")
                .hasMessageNotContaining("INSTALLATION");
    }

    @Test
    void appModeRejectsAMalformedClientIdAndInstallationIdWithoutEchoingThem() {
        for (String clientId : new String[] {"Iv1 abc_SECRET", "Iv1/abc_SECRET", " "}) {
            EnvSecrets secrets =
                    app(Map.of("GITHUB_APP_CLIENT_ID", clientId, "GITHUB_APP_PRIVATE_KEY_FILE", "/k.pem"));

            assertThatThrownBy(() -> secrets.requireValid(GithubAuth.APP))
                    .isInstanceOf(EnvSecrets.InvalidSecretsException.class)
                    .hasMessageContaining("GITHUB_APP_CLIENT_ID")
                    .hasMessageNotContaining("SECRET");
        }
        EnvSecrets badInstallation = app(Map.of(
                "GITHUB_APP_CLIENT_ID", "Iv1.abc",
                "GITHUB_APP_PRIVATE_KEY_FILE", "/k.pem",
                "GITHUB_APP_INSTALLATION_ID", "12x34"));

        assertThatThrownBy(() -> badInstallation.requireValid(GithubAuth.APP))
                .hasMessage("GITHUB_APP_INSTALLATION_ID must be numeric");
    }

    @Test
    void appModeRefusesTheGithubApiKeyEvenWhenItIsSet() {
        EnvSecrets secrets = app(Map.of("GITHUB_API_KEY", GITHUB));

        assertThatThrownBy(secrets::githubApiKey)
                .isInstanceOf(EnvSecrets.InvalidSecretsException.class)
                .hasMessageContaining("GITHUB_API_KEY")
                .hasMessageNotContaining(GITHUB);
        assertThat(secrets.bobApiKey()).isEqualTo(BOB);
    }

    @Test
    void toStringShowsOnlyWhetherTheKeysAreSet() {
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", GITHUB));

        assertThat(secrets.toString())
                .isEqualTo("EnvSecrets[GITHUB_API_KEY=set, BOB_API_KEY=missing]")
                .doesNotContain(GITHUB);
    }
}
