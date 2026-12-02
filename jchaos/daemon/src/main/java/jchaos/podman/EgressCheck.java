package jchaos.podman;

/**
 * The result of the startup and {@code doctor} check of the egress path (architecture 7.2 Network egress), run from a
 * short-lived container of the agent image on the internal network.
 *
 * @param networkInternal   the network {@code network.name} exists and is {@code --internal}
 * @param allowedReachable  a request through the proxy to an allowed host succeeded
 * @param deniedRefused     a request through the proxy to a denied host was refused
 */
public record EgressCheck(boolean networkInternal, boolean allowedReachable, boolean deniedRefused) {

    /** The daemon refuses to start unless this is true (architecture 7.2). */
    public boolean ok() {
        return networkInternal && allowedReachable && deniedRefused;
    }
}
