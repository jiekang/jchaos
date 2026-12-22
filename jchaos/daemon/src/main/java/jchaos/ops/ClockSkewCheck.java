package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import jchaos.config.EnvSecrets;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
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
    private final EnvSecrets secrets;
    private final Clock clock;

    @Inject
    public ClockSkewCheck(GitHubGateway gateway, EnvSecrets secrets, Clock clock) {
        this.gateway = gateway;
        this.secrets = secrets;
        this.clock = clock;
    }

    @Override
    public String name() {
        return "clock skew";
    }

    @Override
    public Result run() {
        try {
            secrets.githubApiKey();
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        }
        Instant serverTime;
        try {
            serverTime = gateway.serverTime();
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
