package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import jchaos.config.EnvSecrets;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.PatCredentials;
import jchaos.github.RateLimitedException;

/**
 * Checks clock skew between the daemon host and GitHub (architecture 3.4, 10.2).
 * Refuses startup / fails doctor check if skew exceeds tolerance (300s). If GitHub is unreachable or rate limited the
 * skew cannot be measured: the check is skipped (not failed), so an outage does not stop the daemon from starting.
 */
@ApplicationScoped
public class ClockSkewCheck implements DoctorCheck {

    public static final Duration MAX_SKEW_TOLERANCE = Duration.ofSeconds(300);

    private final GitHubGateway gateway;
    private final GitHubCredentials credentials;
    private final Clock clock;

    public ClockSkewCheck(GitHubGateway gateway, EnvSecrets secrets, Clock clock) {
        this(gateway, new PatCredentials(secrets), clock);
    }

    @Inject
    public ClockSkewCheck(GitHubGateway gateway, GitHubCredentials credentials, Clock clock) {
        this.gateway = gateway;
        this.credentials = credentials;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "clock skew";
    }

    @Override
    public Result run() {
        Instant serverTime;
        try {
            // the credentials come first: a missing one fails the check, and an App token is minted here, so a
            // GitHub outage while minting skips the check like any other outage
            credentials.token();
            serverTime = gateway.serverTime();
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        } catch (RateLimitedException e) {
            return Result.skipped("GitHub rate limited until " + e.resetAt() + "; clock not checked");
        } catch (GitHubUnavailableException e) {
            return Result.skipped("cannot reach GitHub: " + e.getMessage() + "; clock not checked");
        } catch (RuntimeException e) {
            return Result.fail("failed to read server time: " + e.getMessage());
        }
        Instant localTime = clock.instant();
        Duration skew = Duration.between(serverTime, localTime).abs();
        long skewSeconds = skew.toSeconds();
        if (skew.compareTo(MAX_SKEW_TOLERANCE) > 0) {
            return Result.fail("skew " + skewSeconds + "s exceeds tolerance " + MAX_SKEW_TOLERANCE.toSeconds() + "s");
        }
        return Result.pass("skew " + skewSeconds + "s (tolerance " + MAX_SKEW_TOLERANCE.toSeconds() + "s)");
    }
}
