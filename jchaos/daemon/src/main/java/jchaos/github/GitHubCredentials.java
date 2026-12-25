package jchaos.github;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The credential the daemon presents to GitHub, for the REST API and for the authenticated {@code git fetch} and
 * {@code git push} of the mirror. Callers ask for {@link #token()} each time they need it and never keep it, so an
 * implementation is free to refresh it.
 */
public interface GitHubCredentials {

    /** How the credential was obtained. */
    enum Kind {
        PAT,
        APP
    }

    /**
     * The identity of a GitHub App's bot account.
     *
     * @param slug   the App's slug ({@code [a-z0-9-]+})
     * @param userId the numeric id of the {@code <slug>[bot]} user (digits only)
     */
    record BotUser(String slug, String userId) {

        /** The login GitHub reports for the App, {@code <slug>[bot]}. */
        public String login() {
            return slug + "[bot]";
        }
    }

    /**
     * What GitHub reports about the App's installation on the repository.
     *
     * @param repositorySelection {@code all} or {@code selected}
     * @param permissions         the permissions granted to the installation, by name (for example {@code contents -> write})
     */
    record Installation(String repositorySelection, Map<String, String> permissions) {}

    /** The bearer token for the REST API and the git extra header. */
    String token();

    /** Drops a cached token after GitHub rejected it. A no-op for a static token. */
    void invalidate();

    Kind kind();

    /** App only: {@code <slug>[bot]}, looked up once and cached. Empty for a personal access token. */
    Optional<String> botLogin();

    /** App only: slug and numeric user id of {@code <slug>[bot]}, looked up once and cached. Empty for a personal access token. */
    Optional<BotUser> botUser();

    /** App only: the installation on the repository ({@code GET /repos/{slug}/installation}). Empty for a personal access token. */
    Optional<Installation> installation();

    /** Exact values that must be redacted from logs, errors and agent output. */
    List<String> secretValues();
}
