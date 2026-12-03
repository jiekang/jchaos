package jchaos.fakes;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import jchaos.podman.PodmanClient;

/**
 * A {@link PodmanClient} that records {@code kill} and {@code remove} and refuses every other call, for tests of
 * components that only stop containers.
 */
public final class RecordingPodman {

    /** {@code kill <name>} and {@code remove <name>}, in call order. */
    public final List<String> calls = new ArrayList<>();

    private final PodmanClient client;

    public RecordingPodman() {
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "kill", "remove" -> {
                    calls.add(method.getName() + " " + args[0]);
                    return null;
                }
                case "toString" -> {
                    return "RecordingPodman";
                }
                case "hashCode" -> {
                    return System.identityHashCode(proxy);
                }
                case "equals" -> {
                    return proxy == args[0];
                }
                default -> throw new UnsupportedOperationException(method.getName());
            }
        };
        client = (PodmanClient) Proxy.newProxyInstance(
                PodmanClient.class.getClassLoader(), new Class<?>[] {PodmanClient.class}, handler);
    }

    public PodmanClient client() {
        return client;
    }
}
