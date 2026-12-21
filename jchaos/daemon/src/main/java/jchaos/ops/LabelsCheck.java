package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import jchaos.config.EnvSecrets;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.Labels;
import jchaos.github.RateLimitedException;

/**
 * Checks that every label of the vocabulary (architecture 4.3) exists on the repository (architecture 10.2).
 */
@ApplicationScoped
public class LabelsCheck implements DoctorCheck {

    private final GitHubGateway gateway;
    private final EnvSecrets secrets;

    @Inject
    public LabelsCheck(GitHubGateway gateway, EnvSecrets secrets) {
        this.gateway = gateway;
        this.secrets = secrets;
    }

    @Override
    public String name() {
        return "repository labels";
    }

    @Override
    public Result run() {
        try {
            secrets.githubApiKey();
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        }
        Set<String> remoteLabels;
        try {
            remoteLabels = gateway.labels();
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
