package jchaos.supervisor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.git.Mount;
import jchaos.podman.ContainerSpec;
import jchaos.podman.ContainerState;
import jchaos.podman.EgressCheck;
import jchaos.podman.PodmanClient;

/**
 * A {@link PodmanClient} whose containers run a scripted "agent" in the calling thread, on the real directories that
 * the supervisor mounted: it can commit in {@code /workspace/jdk}, write files into {@code /workspace/job} and exit with any code.
 * It records what the supervisor asked of it.
 */
public final class FakePodman implements PodmanClient {

    /** What a scripted container does, given the host paths of {@code /workspace/jdk} and {@code /workspace/job}. */
    @FunctionalInterface
    public interface Script {
        Exit run(ContainerSpec spec, Path workspace, Path job) throws Exception;
    }

    /** How the container ended; {@link #RUNNING} never ends. */
    public record Exit(int code, boolean oom, boolean running) {
        public static final Exit RUNNING = new Exit(0, false, true);

        public static Exit exited(int code) {
            return new Exit(code, false, false);
        }

        public static Exit killedByOom() {
            return new Exit(137, true, false);
        }
    }

    private final Clock clock;
    private final Map<String, ContainerState> containers = new LinkedHashMap<>();
    public final List<ContainerSpec> runs = new ArrayList<>();
    public final List<String> kills = new ArrayList<>();
    public final List<String> removed = new ArrayList<>();
    public Script script = (spec, workspace, job) -> Exit.exited(0);
    public boolean failRun;
    public String logs = "";
    private int counter;

    public FakePodman(Clock clock) {
        this.clock = clock;
    }

    /** A container that exists with no job, for the tests of containers that vanished. */
    public void forget(String name) {
        containers.remove(name);
    }

    public boolean exists(String name) {
        return containers.containsKey(name);
    }

    public static Path mountOf(ContainerSpec spec, String containerPath) {
        return spec.mounts().stream()
                .filter(mount -> mount.containerPath().equals(containerPath))
                .map(Mount::hostPath)
                .findFirst()
                .orElse(null);
    }

    @Override
    public String run(ContainerSpec spec) {
        if (failRun) {
            throw new IllegalStateException("podman run failed");
        }
        runs.add(spec);
        Exit exit;
        try {
            exit = script.run(spec, mountOf(spec, "/workspace/jdk"), mountOf(spec, "/workspace/job"));
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("the scripted agent failed", e);
        }
        String id = "container-" + (++counter);
        containers.put(
                spec.name(),
                new ContainerState(
                        id,
                        spec.name(),
                        exit.running(),
                        exit.running() ? OptionalInt.empty() : OptionalInt.of(exit.code()),
                        exit.oom(),
                        Optional.of(clock.instant()),
                        exit.running() ? Optional.empty() : Optional.of(clock.instant()),
                        Map.of(LABEL_JOB_ID, spec.jobId())));
        return id;
    }

    @Override
    public Optional<ContainerState> inspect(String name) {
        return Optional.ofNullable(containers.get(name));
    }

    @Override
    public Optional<String> inspectJson(String name) {
        return containers.containsKey(name) ? Optional.of("{\"fake\":true}") : Optional.empty();
    }

    @Override
    public void kill(String name) {
        kills.add(name);
        containers.computeIfPresent(
                name,
                (key, state) -> new ContainerState(
                        state.containerId(),
                        state.name(),
                        false,
                        OptionalInt.of(137),
                        false,
                        state.startedAt(),
                        Optional.of(clock.instant()),
                        state.labels()));
    }

    @Override
    public void remove(String name) {
        removed.add(name);
        containers.remove(name);
    }

    @Override
    public void saveLogs(String name, Path target) {
        try {
            UntrustedFiles.replace(target, logs.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public List<ContainerState> listJobContainers() {
        return List.copyOf(containers.values());
    }

    @Override
    public boolean imageExists(String image) {
        return true;
    }

    @Override
    public Optional<String> imageLabel(String image, String label) {
        return Optional.empty();
    }

    @Override
    public boolean podmanWorks() {
        return true;
    }

    @Override
    public EgressCheck checkEgress(String image, String networkName, String proxyUrl, String allowedHost, String deniedHost) {
        throw new UnsupportedOperationException();
    }
}
