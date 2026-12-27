package jchaos.config;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * {@link Secrets} read from the process environment, which systemd fills from the service's {@code EnvironmentFile}
 * (architecture 10.2, 11). The values are read when asked for, never copied into another object, and {@link #toString}
 * shows only whether they are set.
 *
 * <p>{@link #requireValid(GithubAuth)} is the fail-fast check of the daemon's boot. {@code jchaosctl} never calls it, so
 * the operator CLI works without credentials. In {@link GithubAuth#APP} mode the GitHub credential is the App's
 * {@code GITHUB_APP_*} variables, so {@link #githubApiKey()} fails even when {@code GITHUB_API_KEY} is set: a call site
 * that still wants the personal access token must fail loudly instead of authenticating with the wrong credential.
 */
@ApplicationScoped
public class EnvSecrets implements Secrets {

    public static final String GITHUB_API_KEY = "GITHUB_API_KEY";
    public static final String BOB_API_KEY = "BOB_API_KEY";
    public static final String GITHUB_APP_CLIENT_ID = "GITHUB_APP_CLIENT_ID";
    public static final String GITHUB_APP_INSTALLATION_ID = "GITHUB_APP_INSTALLATION_ID";
    public static final String GITHUB_APP_PRIVATE_KEY_FILE = "GITHUB_APP_PRIVATE_KEY_FILE";

    private static final Pattern CLIENT_ID = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");

    private final Map<String, String> environment;
    private final GithubAuth mode;

    /** The process environment, in the authentication mode of {@code jchaos.github.auth}. */
    @Inject
    public EnvSecrets(JchaosConfig config) {
        this(System.getenv(), config.github().auth());
    }

    /** For tests: a fixed environment in {@link GithubAuth#PAT} mode. */
    public EnvSecrets(Map<String, String> environment) {
        this(environment, GithubAuth.PAT);
    }

    /** For tests: a fixed environment. */
    public EnvSecrets(Map<String, String> environment, GithubAuth mode) {
        this.environment = Map.copyOf(environment);
        this.mode = mode;
    }

    @Override
    public String githubApiKey() {
        if (mode == GithubAuth.APP) {
            throw new InvalidSecretsException(GITHUB_API_KEY + " is not used with jchaos.github.auth=app");
        }
        return require(GITHUB_API_KEY);
    }

    @Override
    public String bobApiKey() {
        return require(BOB_API_KEY);
    }

    /** {@code GITHUB_APP_CLIENT_ID}, the JWT issuer of the App. */
    public String githubAppClientId() {
        return require(GITHUB_APP_CLIENT_ID);
    }

    /** {@code GITHUB_APP_PRIVATE_KEY_FILE}, the path of the App's PEM key. */
    public Path githubAppPrivateKeyFile() {
        return Path.of(require(GITHUB_APP_PRIVATE_KEY_FILE));
    }

    /** {@code GITHUB_APP_PRIVATE_KEY_FILE}, when set. */
    public Optional<Path> githubAppPrivateKeyFileIfSet() {
        return isBlank(GITHUB_APP_PRIVATE_KEY_FILE)
                ? Optional.empty()
                : Optional.of(Path.of(environment.get(GITHUB_APP_PRIVATE_KEY_FILE)));
    }

    /** {@code GITHUB_APP_INSTALLATION_ID}, when set. */
    public Optional<String> githubAppInstallationId() {
        return isBlank(GITHUB_APP_INSTALLATION_ID)
                ? Optional.empty()
                : Optional.of(environment.get(GITHUB_APP_INSTALLATION_ID));
    }

    /** {@link #requireValid(GithubAuth)} for {@link GithubAuth#PAT}. */
    public void requireValid() {
        requireValid(GithubAuth.PAT);
    }

    /**
     * Checks that the credentials of {@code mode} are set and well formed: not blank, and (for the keys) free of
     * whitespace and control characters, the usual damage of a quoted or wrapped line in an environment file.
     * {@link GithubAuth#PAT} needs {@code GITHUB_API_KEY} and {@code BOB_API_KEY}. {@link GithubAuth#APP} needs
     * {@code BOB_API_KEY}, {@code GITHUB_APP_CLIENT_ID}, {@code GITHUB_APP_PRIVATE_KEY_FILE} and, when set, a numeric
     * {@code GITHUB_APP_INSTALLATION_ID}. Variables of the other mode are not checked.
     *
     * @throws InvalidSecretsException naming the variables, never their values
     */
    public void requireValid(GithubAuth mode) {
        List<String> problems = new ArrayList<>();
        if (mode == GithubAuth.APP) {
            checkClientId(problems);
            if (isBlank(GITHUB_APP_PRIVATE_KEY_FILE)) {
                problems.add(GITHUB_APP_PRIVATE_KEY_FILE + " is not set");
            }
            if (!isBlank(GITHUB_APP_INSTALLATION_ID) && !DIGITS.matcher(environment.get(GITHUB_APP_INSTALLATION_ID)).matches()) {
                problems.add(GITHUB_APP_INSTALLATION_ID + " must be numeric");
            }
            checkKey(BOB_API_KEY, problems);
        } else {
            checkKey(GITHUB_API_KEY, problems);
            checkKey(BOB_API_KEY, problems);
        }
        if (!problems.isEmpty()) {
            throw new InvalidSecretsException(String.join("; ", problems));
        }
    }

    private void checkClientId(List<String> problems) {
        if (isBlank(GITHUB_APP_CLIENT_ID)) {
            problems.add(GITHUB_APP_CLIENT_ID + " is not set");
        } else if (!CLIENT_ID.matcher(environment.get(GITHUB_APP_CLIENT_ID)).matches()) {
            problems.add(GITHUB_APP_CLIENT_ID + " has an invalid format");
        }
    }

    private void checkKey(String name, List<String> problems) {
        Optional<String> value = Optional.ofNullable(environment.get(name));
        if (value.isEmpty() || value.get().isBlank()) {
            problems.add(name + " is not set");
        } else if (value.get().chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            problems.add(name + " contains whitespace or control characters");
        }
    }

    private boolean isBlank(String name) {
        String value = environment.get(name);
        return value == null || value.isBlank();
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
