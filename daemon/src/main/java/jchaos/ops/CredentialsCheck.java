package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jchaos.config.EnvSecrets;
import jchaos.config.GithubAuth;
import jchaos.config.JchaosConfig;

/**
 * The credentials of the selected {@code jchaos.github.auth} mode are present and well formed in the environment
 * (architecture 10.2, 11). Never prints a value.
 */
@ApplicationScoped
public class CredentialsCheck implements DoctorCheck {

    private final EnvSecrets secrets;
    private final GithubAuth mode;

    @Inject
    public CredentialsCheck(EnvSecrets secrets, JchaosConfig config) {
        this(secrets, config.github().auth());
    }

    public CredentialsCheck(EnvSecrets secrets, GithubAuth mode) {
        this.secrets = secrets;
        this.mode = mode;
    }

    @Override
    public String name() {
        return "credentials";
    }

    @Override
    public Result run() {
        try {
            secrets.requireValid(mode);
            return Result.pass(mode == GithubAuth.APP
                    ? "GitHub App credentials and BOB_API_KEY are set"
                    : "GITHUB_API_KEY and BOB_API_KEY are set");
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        }
    }
}
