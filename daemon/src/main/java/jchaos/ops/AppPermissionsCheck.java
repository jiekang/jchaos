package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import jchaos.config.EnvSecrets;
import jchaos.config.JchaosConfig;
import jchaos.github.AppCredentials;
import jchaos.github.GitHubAuthException;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubGateway;
import jchaos.github.GitHubUnavailableException;
import jchaos.github.RateLimitedException;

/**
 * The GitHub App counterpart of {@link TokenScopesCheck} (architecture 10.2, 11). It mints an installation token, which
 * proves the client ID, the private key and the installation, then confirms that the installation covers the one
 * repository ({@code repository_selection=selected}) and that its permissions are exactly the set the daemon needs
 * ({@link AppCredentials#PERMISSIONS}). Any further permission ({@code workflows}, {@code administration},
 * {@code members}, {@code organization_*}, {@code repository_hooks} and so on) fails the check, as a prohibited scope
 * fails the check of a classic token. Skipped for a personal access token. Reports names, never tokens.
 */
@ApplicationScoped
public class AppPermissionsCheck implements DoctorCheck {

    private final GitHubGateway gateway;
    private final GitHubCredentials credentials;
    private final JchaosConfig config;

    @Inject
    public AppPermissionsCheck(GitHubGateway gateway, GitHubCredentials credentials, JchaosConfig config) {
        this.gateway = gateway;
        this.credentials = credentials;
        this.config = config;
    }

    @Override
    public String name() {
        return "github app";
    }

    @Override
    public Result run() {
        if (credentials.kind() != GitHubCredentials.Kind.APP) {
            return Result.skipped("not used with jchaos.github.auth=pat");
        }
        String selection;
        Map<String, String> granted;
        try {
            credentials.token();
            Optional<String> repositorySelection = gateway.installationRepositorySelection();
            Optional<Map<String, String>> permissions = gateway.installationPermissions();
            if (repositorySelection.isEmpty() || permissions.isEmpty()) {
                return Result.fail("GitHub reported no installation of the App on " + config.repo().slug());
            }
            selection = repositorySelection.get();
            granted = permissions.get();
        } catch (RateLimitedException e) {
            return Result.skipped("GitHub rate limited until " + e.resetAt() + "; App not checked");
        } catch (GitHubUnavailableException e) {
            return Result.skipped("cannot reach GitHub: " + e.getMessage() + "; App not checked");
        } catch (EnvSecrets.InvalidSecretsException | GitHubAuthException e) {
            return Result.fail(e.getMessage());
        } catch (RuntimeException e) {
            return Result.fail("failed to check the GitHub App: " + e.getMessage());
        }

        List<String> problems = new ArrayList<>();
        if (!"selected".equals(selection)) {
            problems.add("the installation covers " + ("all".equals(selection) ? "all repositories" : "an unknown selection")
                    + " (repository_selection=" + selection + "): install the App on " + config.repo().slug() + " only");
        }
        List<String> missing = new ArrayList<>();
        AppCredentials.PERMISSIONS.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .filter(required -> !required.getValue().equals(granted.get(required.getKey())))
                .forEach(required -> missing.add(required.getKey() + ":" + required.getValue()));
        if (!missing.isEmpty()) {
            problems.add("missing permissions: " + String.join(", ", missing));
        }
        List<String> extra = new ArrayList<>();
        new TreeMap<>(granted).keySet().stream()
                .filter(permission -> !AppCredentials.PERMISSIONS.containsKey(permission))
                .forEach(extra::add);
        if (!extra.isEmpty()) {
            problems.add("prohibited permissions: " + String.join(", ", extra));
        }
        if (!problems.isEmpty()) {
            return Result.fail(String.join("; ", problems));
        }
        return Result.pass("installation covers " + config.repo().slug() + " only; permissions: "
                + String.join(", ", new TreeMap<>(granted).entrySet().stream()
                        .map(e -> e.getKey() + ":" + e.getValue())
                        .toList()));
    }
}
