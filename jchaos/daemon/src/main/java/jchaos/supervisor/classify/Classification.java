package jchaos.supervisor.classify;

import java.util.Optional;

/**
 * The verdict on a finished job container.
 *
 * @param verdict       what happened
 * @param failureReason {@code jobs.failure_reason} for {@code FAILED} and {@code BOB_UNAVAILABLE}, empty for success
 */
public record Classification(Verdict verdict, Optional<String> failureReason) {

    public static final String TIMEOUT = "TIMEOUT";
    public static final String OOM_KILLED = "OOM_KILLED";
    public static final String LIMIT_REACHED = "LIMIT_REACHED";
    public static final String BOB_UNAVAILABLE = "BOB_UNAVAILABLE";
    public static final String INVALID_RESULT = "INVALID_RESULT";
    /** Followed by the exit code, for example {@code NON_ZERO_EXIT_3}. */
    public static final String NON_ZERO_EXIT = "NON_ZERO_EXIT_";

    public enum Verdict {
        /** The agent finished (or the release passed). */
        SUCCEEDED,
        /** A workload or agent failure: consumes an attempt (architecture 7.5.1). */
        FAILED,
        /** Bob authentication or outage: an infrastructure fault, no attempt consumed, the dispatcher pauses. */
        BOB_UNAVAILABLE
    }

    public Classification {
        if ((verdict == Verdict.SUCCEEDED) == failureReason.isPresent()) {
            throw new IllegalArgumentException("a failure reason goes with every verdict but SUCCEEDED");
        }
    }

    static Classification succeeded() {
        return new Classification(Verdict.SUCCEEDED, Optional.empty());
    }

    static Classification failed(String reason) {
        return new Classification(Verdict.FAILED, Optional.of(reason));
    }

    static Classification bobUnavailable() {
        return new Classification(Verdict.BOB_UNAVAILABLE, Optional.of(BOB_UNAVAILABLE));
    }

    /** Whether the attempt counter goes up (architecture 7.5.1). */
    public boolean consumesAttempt() {
        return verdict == Verdict.FAILED;
    }

    /** Whether the dispatcher pauses for {@code bob.outage-pause} (architecture 5.3 rule 5). */
    public boolean pausesDispatcher() {
        return verdict == Verdict.BOB_UNAVAILABLE;
    }
}
