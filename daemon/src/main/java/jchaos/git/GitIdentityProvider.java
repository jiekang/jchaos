package jchaos.git;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubUnavailableException;

/**
 * The commit identity the daemon and its agents use right now. A personal access token gives {@link GitIdentity#DEFAULT}.
 * A GitHub App gives its bot identity, looked up once on first use (so an unreachable GitHub does not block the boot)
 * and cached for the life of the process.
 */
@ApplicationScoped
public class GitIdentityProvider {

    private final GitHubCredentials credentials;
    private volatile GitIdentity resolved;

    @Inject
    public GitIdentityProvider(GitHubCredentials credentials) {
        this.credentials = credentials;
    }

    /**
     * @throws GitHubUnavailableException if the bot user cannot be looked up, or GitHub answered with something that
     *                                    is not a valid identity (a retried outage, never a wrong identity)
     */
    public GitIdentity identity() {
        if (credentials.kind() != GitHubCredentials.Kind.APP) {
            return GitIdentity.DEFAULT;
        }
        GitIdentity known = resolved;
        if (known != null) {
            return known;
        }
        synchronized (this) {
            if (resolved == null) {
                resolved = lookUp();
            }
            return resolved;
        }
    }

    private GitIdentity lookUp() {
        Optional<GitHubCredentials.BotUser> bot = credentials.botUser();
        GitHubCredentials.BotUser user = bot.orElseThrow(
                () -> new GitHubUnavailableException("the GitHub App has no bot user", null));
        try {
            return GitIdentity.forBot(user.slug(), Long.parseLong(user.userId()));
        } catch (IllegalArgumentException e) {
            throw new GitHubUnavailableException("GitHub returned an invalid bot user", e);
        }
    }
}
