package jchaos.github;

import java.util.List;
import java.util.Optional;
import jchaos.config.Secrets;

/** {@link GitHubCredentials} backed by the personal access token {@code GITHUB_API_KEY}, read from {@link Secrets} on every call. */
public final class PatCredentials implements GitHubCredentials {

    private final Secrets secrets;

    public PatCredentials(Secrets secrets) {
        this.secrets = secrets;
    }

    @Override
    public String token() {
        return secrets.githubApiKey();
    }

    @Override
    public void invalidate() {
        // a personal access token is static: there is nothing to drop
    }

    @Override
    public Kind kind() {
        return Kind.PAT;
    }

    @Override
    public Optional<String> botLogin() {
        return Optional.empty();
    }

    @Override
    public Optional<BotUser> botUser() {
        return Optional.empty();
    }

    @Override
    public Optional<Installation> installation() {
        return Optional.empty();
    }

    @Override
    public List<String> secretValues() {
        return List.of(secrets.githubApiKey());
    }

    @Override
    public String toString() {
        return "PatCredentials[]";
    }
}
