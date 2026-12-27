package jchaos.github;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Clock;
import jchaos.config.EnvSecrets;
import jchaos.config.GithubAuth;
import jchaos.config.JchaosConfig;

/**
 * Application-wide beans of the github package: the one {@link GitHubCredentials}, chosen by
 * {@code jchaos.github.auth}.
 */
@ApplicationScoped
public class GitHubBeans {

    @Produces
    @Singleton
    public GitHubCredentials gitHubCredentials(JchaosConfig config, EnvSecrets secrets, Clock clock) {
        if (config.github().auth() == GithubAuth.APP) {
            return new AppCredentials(
                    secrets.githubAppClientId(),
                    AppPrivateKey.load(secrets.githubAppPrivateKeyFile()),
                    secrets.githubAppInstallationId(),
                    config.repo().slug(),
                    clock,
                    HttpClient.newBuilder()
                            .connectTimeout(DefaultGitHubGateway.DEFAULT_CONNECT_TIMEOUT)
                            .followRedirects(HttpClient.Redirect.NORMAL)
                            .build(),
                    URI.create("https://api.github.com"));
        }
        return new PatCredentials(secrets);
    }
}
