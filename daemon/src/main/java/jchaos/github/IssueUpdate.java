package jchaos.github;

import java.util.Optional;

/**
 * A change to an issue. Empty fields are left alone.
 *
 * @param title  a new title
 * @param body   a new body; if it has no marker the Gateway re-appends the issue's existing one
 * @param state  {@code open} or {@code closed}
 * @param reason when closing, {@code completed} (merged) or {@code not_planned} (every other terminal state)
 */
public record IssueUpdate(Optional<String> title, Optional<String> body, Optional<State> state, Optional<Reason> reason) {

    /** The state of an issue. */
    public enum State {
        OPEN,
        CLOSED
    }

    /** The {@code state_reason} of a closed issue. */
    public enum Reason {
        COMPLETED,
        NOT_PLANNED
    }

    public static IssueUpdate body(String body) {
        return new IssueUpdate(Optional.empty(), Optional.of(body), Optional.empty(), Optional.empty());
    }

    public static IssueUpdate close(Reason reason) {
        return new IssueUpdate(Optional.empty(), Optional.empty(), Optional.of(State.CLOSED), Optional.of(reason));
    }

    public static IssueUpdate reopen() {
        return new IssueUpdate(Optional.empty(), Optional.empty(), Optional.of(State.OPEN), Optional.empty());
    }
}
