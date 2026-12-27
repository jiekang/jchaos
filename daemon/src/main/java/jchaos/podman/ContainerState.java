package jchaos.podman;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The parts of {@code podman inspect} the supervisor and the recovery pass use (architecture 7.5.2).
 *
 * @param containerId the full container id
 * @param name        the container name
 * @param running     {@code State.Running}
 * @param exitCode    {@code State.ExitCode}, present once the container has exited
 * @param oomKilled   {@code State.OOMKilled}
 * @param startedAt   {@code State.StartedAt}
 * @param finishedAt  {@code State.FinishedAt}, present once the container has exited
 * @param labels      the labels, including {@code jchaos.job_id}, {@code jchaos.bug_id} and {@code jchaos.kind}
 */
public record ContainerState(
        String containerId,
        String name,
        boolean running,
        OptionalInt exitCode,
        boolean oomKilled,
        Optional<Instant> startedAt,
        Optional<Instant> finishedAt,
        Map<String, String> labels) {

    public ContainerState {
        labels = Map.copyOf(labels);
    }

    public Optional<String> jobId() {
        return Optional.ofNullable(labels.get(PodmanClient.LABEL_JOB_ID));
    }
}
