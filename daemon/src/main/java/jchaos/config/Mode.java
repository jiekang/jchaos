package jchaos.config;

/**
 * Operating mode (architecture 3.5). Read at startup only. The default is {@link #STAGE}, so a fresh or misconfigured
 * daemon cannot push or merge anything.
 */
public enum Mode {
    STAGE,
    PRODUCTION;

    /** The lower-case name stored in {@code sync_state} and shown by {@code jchaosctl status}. */
    public String wire() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
