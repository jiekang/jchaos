package jchaos.github;

/**
 * GitHub rejected the credentials (HTTP 401): the token is expired, revoked, malformed, or not authorised for the
 * repository. Retrying the same request with the same token does not help, so the Gateway does not retry; the caller
 * logs one line and tries again on a later tick. The message names the request and GitHub's own reason, never the token.
 */
public class GitHubAuthException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public GitHubAuthException(String message) {
        super(message);
    }
}
