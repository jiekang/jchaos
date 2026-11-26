package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jchaos.config.EnvSecrets;

/** The two credentials are present and well formed in the environment (architecture 10.2, 11). Never prints a value. */
@ApplicationScoped
public class CredentialsCheck implements DoctorCheck {

    private final EnvSecrets secrets;

    @Inject
    public CredentialsCheck(EnvSecrets secrets) {
        this.secrets = secrets;
    }

    @Override
    public String name() {
        return "credentials";
    }

    @Override
    public Result run() {
        try {
            secrets.requireValid();
            return Result.pass("GITHUB_API_KEY and BOB_API_KEY are set");
        } catch (EnvSecrets.InvalidSecretsException e) {
            return Result.fail(e.getMessage());
        }
    }
}
