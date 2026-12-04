package jchaos.e2e.recovery;

/**
 * The daemon process dying at an exact point of its work (WP6.4). It is an {@link Error} on purpose: no component of the
 * daemon catches {@code Throwable}, and the {@code catch (Exception)} blocks of the watch cycle, the recovery pass and
 * the services must not swallow a kill. Whatever the daemon had written before the throw survives, nothing after it runs.
 */
public final class SimulatedCrash extends Error {

    private static final long serialVersionUID = 1L;

    public SimulatedCrash(String where) {
        super("simulated kill " + where, null, false, false);
    }
}
