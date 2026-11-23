package jchaos.model;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * {@code jobs.state} (architecture 14.1 conventions). The column holds the upper-case name.
 *
 * <p>The state moves {@code QUEUED -> RUNNING -> SUCCEEDED | FAILED | CANCELLED}. {@link #LOST} and
 * {@link #INTERRUPTED} are transient: the next supervisor tick returns the same row to {@link #QUEUED}. A failed
 * attempt with attempts left also returns the same row to {@code QUEUED} (with {@code attempt + 1}), so a row stays
 * {@code FAILED} only when its attempts are exhausted.
 */
public enum JobState {
    QUEUED,
    RUNNING,
    SUCCEEDED,
    FAILED,
    LOST,
    INTERRUPTED,
    CANCELLED;

    private static final Set<JobState> TERMINAL = EnumSet.of(SUCCEEDED, FAILED, CANCELLED);

    /** {@code SUCCEEDED}, {@code FAILED} (attempts exhausted) and {@code CANCELLED}. */
    public boolean isTerminal() {
        return TERMINAL.contains(this);
    }

    /**
     * The states covered by the partial unique index {@code jobs_one_active}: at most one job of a
     * {@code (bug_id, kind)} may be in one of them.
     */
    public boolean isActive() {
        return !isTerminal();
    }

    /** The value stored in {@code jobs.state}. */
    public String wire() {
        return name();
    }

    public static JobState fromWire(String value) {
        return valueOf(value.toUpperCase(Locale.ROOT));
    }
}
