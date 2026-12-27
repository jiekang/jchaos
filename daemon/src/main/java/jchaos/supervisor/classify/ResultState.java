package jchaos.supervisor.classify;

/** What the supervisor found at {@code /workspace/job/result.json} after the container exited. */
public enum ResultState {
    /** Present and valid for the job (schema and the checks of {@code ResultChecker}). */
    VALID,
    /** No file, or a file that could not be read safely (a symbolic link, too large). */
    MISSING,
    /** A file that failed the schema or the checks. */
    INVALID
}
