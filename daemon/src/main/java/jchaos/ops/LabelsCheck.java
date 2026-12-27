package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jchaos.config.EnvSecrets;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.Labels;
import jchaos.github.PatCredentials;
import jchaos.github.RateLimitedException;

/**
 * Checks that every label of the vocabulary (architecture 4.3) exists on the repository (architecture 10.2).
 */
@ApplicationScoped
public class LabelsCheck implements DoctorCheck {

    private final GitHubGateway gateway;
    private final GitHubCredentials credentials;

    public LabelsCheck(GitHubGateway gateway, EnvSecrets secrets) {
        this(gateway, new PatCredentials(secrets));
    }

    @Inject
    public LabelsCheck(GitHubGateway gateway, GitHubCredentials credentials) {
        this.gateway = gateway;
        this.credentials = credentials;
    }

    @Override
    public String name() {
        return "repository labels";
    }

    @Override
    public Result run() {
        Set<String> remoteLabels;
        try {
            // the credentials come first: a missing one fails the check, and an App token is minted here
            credentials.token();
            remoteLabels = gateway.labels();
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        } catch (RateLimitedException e) {
            return Result.fail("rate limited until " + e.resetAt());
        } catch (GitHubUnavailableException e) {
            return Result.fail("cannot reach GitHub: " + e.getMessage());
        } catch (RuntimeException e) {
            return Result.fail("failed to check repository labels: " + e.getMessage());
        }
        List<String> missing = new ArrayList<>();
        for (String required : Labels.ALL) {
            if (!remoteLabels.contains(required)) {
                missing.add(required);
            }
        }
        if (!missing.isEmpty()) {
            return Result.fail("missing repository labels: " + String.join(", ", missing));
        }
        return Result.pass("all " + Labels.ALL.size() + " required labels present");
    }
}
