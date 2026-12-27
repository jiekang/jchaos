package jchaos.github;

/**
 * GitHub could not be reached or answered with a server error after the Gateway's own retries. The daemon degrades to
 * "continue running already-queued jobs, create nothing new" (architecture 4.1) and raises an alert after 15 minutes.
 */
public class GitHubUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public GitHubUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
