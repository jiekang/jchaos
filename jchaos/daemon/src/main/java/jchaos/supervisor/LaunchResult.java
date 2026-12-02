package jchaos.supervisor;

/** The outcome of {@link ContainerSupervisor#launch}. */
public enum LaunchResult {
    /** The container runs and the job is {@code RUNNING}. */
    STARTED,
    /** The job is no longer {@code QUEUED} (cancelled, or already launched), or its {@code not_before} is in the future. */
    NOT_QUEUED,
    /** Podman could not start the container. The job is {@code LOST}: an infrastructure fault, no attempt consumed. */
    START_FAILED
}
