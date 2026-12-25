package jchaos.config;

/**
 * How the daemon authenticates to GitHub ({@code jchaos.github.auth}). Read at startup only. The default is {@link #PAT},
 * the fine-grained personal access token in {@code GITHUB_API_KEY}.
 */
public enum GithubAuth {
    /** A personal access token ({@code GITHUB_API_KEY}). */
    PAT,
    /** A GitHub App installed on the repository ({@code GITHUB_APP_*}). */
    APP
}
