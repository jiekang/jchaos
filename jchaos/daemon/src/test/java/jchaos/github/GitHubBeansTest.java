package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import jchaos.config.EnvSecrets;
import jchaos.config.GithubAuth;
import jchaos.config.JchaosConfig;
import jchaos.fakes.TestConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code jchaos.github.auth} picks the {@link GitHubCredentials} implementation. */
class GitHubBeansTest {

    @TempDir
    Path dir;

    @Test
    void patModeProducesPatCredentials() {
        JchaosConfig config = TestConfig.of(dir);
        EnvSecrets secrets = new EnvSecrets(Map.of("GITHUB_API_KEY", "ghp_0123456789abcdef", "BOB_API_KEY", "bob"));

        GitHubCredentials credentials = new GitHubBeans().gitHubCredentials(config, secrets, Clock.systemUTC());

        assertThat(credentials).isInstanceOf(PatCredentials.class);
        assertThat(credentials.kind()).isEqualTo(GitHubCredentials.Kind.PAT);
    }

    @Test
    void appModeProducesAppCredentialsFromTheKeyFile() throws Exception {
        Path key = AppKeys.write(dir.resolve("app.pem"), AppKeys.pkcs1Pem(AppKeys.rsa(2048)));
        JchaosConfig config = TestConfig.of(dir, Map.of("jchaos.github.auth", "app"));
        EnvSecrets secrets = new EnvSecrets(
                Map.of(
                        "BOB_API_KEY", "bob",
                        "GITHUB_APP_CLIENT_ID", "Iv1.abc",
                        "GITHUB_APP_PRIVATE_KEY_FILE", key.toString()),
                GithubAuth.APP);

        GitHubCredentials credentials = new GitHubBeans().gitHubCredentials(config, secrets, Clock.systemUTC());

        assertThat(credentials).isInstanceOf(AppCredentials.class);
        assertThat(credentials.kind()).isEqualTo(GitHubCredentials.Kind.APP);
    }

    @Test
    void appModeWithAMissingKeyFileFails() {
        JchaosConfig config = TestConfig.of(dir, Map.of("jchaos.github.auth", "app"));
        EnvSecrets secrets = new EnvSecrets(
                Map.of(
                        "BOB_API_KEY", "bob",
                        "GITHUB_APP_CLIENT_ID", "Iv1.abc",
                        "GITHUB_APP_PRIVATE_KEY_FILE", dir.resolve("missing.pem").toString()),
                GithubAuth.APP);

        assertThatThrownBy(() -> new GitHubBeans().gitHubCredentials(config, secrets, Clock.systemUTC()))
                .isInstanceOf(AppPrivateKey.InvalidAppKeyException.class);
    }
}
