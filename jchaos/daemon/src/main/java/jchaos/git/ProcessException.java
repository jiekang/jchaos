package jchaos.git;

/**
 * A command that could not be started, timed out, or (for {@link ProcessRunner#runChecked}) exited non-zero. The
 * message names the command line and the exit status, never environment values or captured output beyond a short,
 * redacted tail.
 */
public class ProcessException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final transient ProcessResult result;

    /** For a command that did not start. */
    public ProcessException(String message, Throwable cause) {
        super(message, cause);
        this.result = null;
    }

    /** For a command that ran and failed. */
    public ProcessException(String message, ProcessResult result) {
        super(message);
        this.result = result;
    }

    /** The result of a command that ran, or {@code null} if it never started. */
    public ProcessResult result() {
        return result;
    }
}
