package jchaos.config;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Map;
import java.util.Optional;

/**
 * {@link Secrets} read from the process environment, which systemd fills from the service's {@code EnvironmentFile}
 * (architecture 10.2, 11). The values are read when asked for, never copied into another object, and {@link #toString}
 * shows only whether they are set.
 *
 * <p>{@link #requireValid()} is the fail-fast check of the daemon's boot. {@code jchaosctl} never calls it, so the
 * operator CLI works without credentials.
 */
@ApplicationScoped
public class EnvSecrets implements Secrets {

    public static final String GITHUB_API_KEY = "GITHUB_API_KEY";
    public static final String BOB_API_KEY = "BOB_API_KEY";

    private final Map<String, String> environment;

    public EnvSecrets() {
        this(System.getenv());
    }

    /** For tests: a fixed environment. */
    public EnvSecrets(Map<String, String> environment) {
        this.environment = Map.copyOf(environment);
    }

    @Override
    public String githubApiKey() {
        return require(GITHUB_API_KEY);
    }

    @Override
    public String bobApiKey() {
        return require(BOB_API_KEY);
    }

    /**
     * Checks that both keys are set and well formed: not blank, and free of whitespace and control characters (the
     * usual damage of a quoted or wrapped line in an environment file).
     *
     * @throws InvalidSecretsException naming the variables, never their values
     */
    public void requireValid() {
        java.util.List<String> problems = new java.util.ArrayList<>();
        for (String name : java.util.List.of(GITHUB_API_KEY, BOB_API_KEY)) {
            Optional<String> value = Optional.ofNullable(environment.get(name));
            if (value.isEmpty() || value.get().isBlank()) {
                problems.add(name + " is not set");
            } else if (value.get().chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
                problems.add(name + " contains whitespace or control characters");
            }
        }
        if (!problems.isEmpty()) {
            throw new InvalidSecretsException(String.join("; ", problems));
        }
    }

    private String require(String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw new InvalidSecretsException(name + " is not set");
        }
        return value;
    }

    @Override
    public String toString() {
        return "EnvSecrets[" + GITHUB_API_KEY + (environment.containsKey(GITHUB_API_KEY) ? "=set" : "=missing") + ", "
                + BOB_API_KEY + (environment.containsKey(BOB_API_KEY) ? "=set" : "=missing") + "]";
    }

    /** A credential is missing or malformed. The message names variables only. */
    public static class InvalidSecretsException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public InvalidSecretsException(String message) {
            super(message);
        }
    }
}
