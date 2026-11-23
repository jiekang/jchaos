package jchaos.store;

/**
 * The SQLite {@code synchronous} level of a write transaction (architecture 3.4.5, 4.5). The connection default is
 * {@link #NORMAL}.
 */
public enum Durability {
    /** {@code synchronous=NORMAL}: every write that is not listed under {@link #FULL}. */
    NORMAL,
    /**
     * {@code synchronous=FULL}: job state transitions ({@code QUEUED -> RUNNING} and the terminal states), the
     * {@code READY} result, and the {@code intent} events, so that a power loss cannot lose a transition that GitHub or
     * a container already reflects.
     */
    FULL
}
