package jchaos.config;

/**
 * The two credentials of the system (architecture 11), {@code GITHUB_API_KEY} and {@code BOB_API_KEY}. They come from
 * the daemon's environment (the systemd environment file of the service account) and are never part of
 * {@link JchaosConfig}, events, logs or error messages. Implementations must redact in {@code toString}.
 */
public interface Secrets {

    /** {@code GITHUB_API_KEY}. Used only by {@code jchaos.github.GitHubGateway} and its authenticated git push. */
    String githubApiKey();

    /** {@code BOB_API_KEY}. Passed to containers as {@code --env BOB_API_KEY}, never as a value on a command line. */
    String bobApiKey();
}
