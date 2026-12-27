package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.config.EnvSecrets;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.PatCredentials;
import jchaos.github.RateLimitedException;

/**
 * Checks GitHub token scopes from {@code X-OAuth-Scopes} response header (architecture 10.2, 11).
 * <p>
 * Fine-grained tokens return no {@code X-OAuth-Scopes} header and pass as fine-grained.
 * Classic tokens must have {@code repo} (or {@code public_repo}) and must not have prohibited scopes
 * (workflow, admin scopes). The Actions write permission of a fine-grained token cannot be read from the header, so
 * it is not checked.
 */
@ApplicationScoped
public class TokenScopesCheck implements DoctorCheck {

    private static final Set<String> PROHIBITED_SCOPES = Set.of(
            "workflow",
            "admin:org",
            "admin:public_key",
            "admin:repo_hook",
            "admin:org_hook",
            "admin:enterprise",
            "admin:gpg_key",
            "admin:ssh_signing_key",
            "write:packages",
            "delete_repo",
            "write:org"
    );

    private final GitHubGateway gateway;
    private final GitHubCredentials credentials;

    public TokenScopesCheck(GitHubGateway gateway, EnvSecrets secrets) {
        this(gateway, new PatCredentials(secrets));
    }

    @Inject
    public TokenScopesCheck(GitHubGateway gateway, GitHubCredentials credentials) {
        this.gateway = gateway;
        this.credentials = credentials;
    }

    @Override
    public String name() {
        return "token scopes";
    }

    @Override
    public Result run() {
        if (credentials.kind() == GitHubCredentials.Kind.APP) {
            return Result.skipped("not used with jchaos.github.auth=app (see the github app check)");
        }
        try {
            credentials.token();
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        }
        Optional<String> header;
        try {
            header = gateway.tokenScopes();
        } catch (RateLimitedException e) {
            return Result.skipped("GitHub rate limited until " + e.resetAt() + "; scopes not checked");
        } catch (GitHubUnavailableException e) {
            return Result.skipped("cannot reach GitHub: " + e.getMessage() + "; scopes not checked");
        } catch (RuntimeException e) {
            return Result.fail("failed to check token scopes: " + e.getMessage());
        }
        if (header.isEmpty() || header.get().isBlank()) {
            return Result.pass("fine-grained token");
        }
        List<String> scopes = Arrays.stream(header.get().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        for (String scope : scopes) {
            if (PROHIBITED_SCOPES.contains(scope)) {
                return Result.fail("token has prohibited scope: " + scope);
            }
        }
        if (!scopes.contains("repo") && !scopes.contains("public_repo")) {
            return Result.fail("missing required scope: repo");
        }
        return Result.pass("scopes: " + String.join(", ", scopes));
    }
}
