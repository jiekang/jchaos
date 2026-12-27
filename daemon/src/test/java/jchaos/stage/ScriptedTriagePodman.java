package jchaos.stage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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
 * A {@link PodmanClient} for the in-process stage test. A container "runs" at once, in the calling thread: it reads
 * the {@code job.json} that the supervisor mounted at {@code /workspace/job} and writes the {@code result.json} that the stub
 * {@code bob} writes for that bug (see {@code docker/stub/bob}, the table {@code BY_BUG}). It runs <b>triage jobs
 * only</b>: any other kind fails the launch loudly, so a non-triage job that reached a container in stage mode cannot
 * go unnoticed.
 */
final class ScriptedTriagePodman implements PodmanClient {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Clock clock;
    private final Map<String, ContainerState> containers = new LinkedHashMap<>();
    final List<ContainerSpec> runs = new ArrayList<>();

    ScriptedTriagePodman(Clock clock) {
        this.clock = clock;
    }

    /** The {@code result.json} of the stub for a triage of {@code bugId}. */
    static String triageResult(String bugId) {
        boolean exclude = bugId.equals(StageWorld.EXCLUDED_BUG);
        boolean security = bugId.equals(StageWorld.SECURITY_BUG);
        String summary = exclude
                ? "Stub triage: excluded."
                : security ? "Stub triage: accepted, security fix." : "Stub triage: accepted.";
        return "{\"schema\":\"jchaos.result.v1\",\"kind\":\"triage\",\"bug_id\":\"%s\",\"outcome\":\"%s\",\"security\":%s,\"summary\":\"%s\"}"
                .formatted(bugId, exclude ? "EXCLUDE" : "ACCEPT", security, summary);
    }

    @Override
    public String run(ContainerSpec spec) {
        Path job = spec.mounts().stream()
                .filter(mount -> mount.containerPath().equals("/workspace/job"))
                .map(Mount::hostPath)
                .findFirst()
                .orElseThrow();
        try {
            JsonNode input = JSON.readTree(Files.readString(job.resolve("job.json"), StandardCharsets.UTF_8));
            String kind = input.path("kind").asText();
            if (!kind.equals("triage")) {
                throw new IllegalStateException("a " + kind + " job reached a container in stage mode");
            }
            Files.writeString(
                    job.resolve("result.json"), triageResult(input.path("bug_id").asText()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        runs.add(spec);
        String id = "container-" + runs.size();
        containers.put(
                spec.name(),
                new ContainerState(
                        id,
                        spec.name(),
                        false,
                        OptionalInt.of(0),
                        false,
                        Optional.of(clock.instant()),
                        Optional.of(clock.instant()),
                        Map.of(LABEL_JOB_ID, spec.jobId())));
        return id;
    }

    @Override
    public Optional<ContainerState> inspect(String name) {
        return Optional.ofNullable(containers.get(name));
    }

    @Override
    public Optional<String> inspectJson(String name) {
        return containers.containsKey(name) ? Optional.of("{\"scripted\":true}") : Optional.empty();
    }

    @Override
    public void kill(String name) {}

    @Override
    public void remove(String name) {
        containers.remove(name);
    }

    @Override
    public void saveLogs(String name, Path target) {
        try {
            Files.writeString(target, "", StandardCharsets.UTF_8);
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
