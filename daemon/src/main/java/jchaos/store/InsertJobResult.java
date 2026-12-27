package jchaos.store;

/** The outcome of {@link StateWriter#insertJob}. */
public enum InsertJobResult {
    /** The row was inserted. */
    INSERTED,
    /** A row with the same {@code (bug_id, kind, trigger_fingerprint)} exists: the trigger already fired. */
    DUPLICATE_TRIGGER,
    /** A different non-terminal job of the same {@code (bug_id, kind)} exists (one active job per bug and kind). */
    ACTIVE_JOB_EXISTS
}
