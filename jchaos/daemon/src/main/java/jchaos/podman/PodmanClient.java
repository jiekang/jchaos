package jchaos.podman;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Rootless Podman, through {@code ProcessRunner} only (architecture 7.2). Every call has a timeout. The daemon's
 * {@code BOB_API_KEY} is handed to {@code podman run} through the environment of the {@code podman} process and named
 * on the command line as {@code --env BOB_API_KEY}, so the value is never visible in a process listing.
 */
public interface PodmanClient {

    String LABEL_JOB_ID = "jchaos.job_id";
    String LABEL_BUG_ID = "jchaos.bug_id";
    String LABEL_KIND = "jchaos.kind";

    /** The image label that carries the Bob Shell version. */
    String LABEL_BOB_VERSION = "jchaos.bob-version";

    /** Starts the container detached and returns its id. */
    String run(ContainerSpec spec);

    /** The state of a container, or empty if it does not exist. */
    Optional<ContainerState> inspect(String containerNameOrId);

    /** The raw {@code podman inspect} JSON, for {@code jobs/<job_id>/inspect.json}. Empty if the container is gone. */
    Optional<String> inspectJson(String containerNameOrId);

    /** {@code podman kill -s SIGKILL}. Idempotent: a container that is gone or stopped is not an error. */
    void kill(String containerNameOrId);

    /** {@code podman rm -f}. Idempotent. */
    void remove(String containerNameOrId);

    /** Writes {@code podman logs} (stdout and stderr) to {@code target}, for {@code container-stderr.log}. */
    void saveLogs(String containerNameOrId, Path target);

    /** The containers, running or not, that carry the {@code jchaos.job_id} label. */
    List<ContainerState> listJobContainers();

    /** Whether the image is present locally. */
    boolean imageExists(String image);

    /** One label of a local image, for example {@link #LABEL_BOB_VERSION}. */
    Optional<String> imageLabel(String image, String label);

    /** {@code podman info} succeeds: rootless Podman works. */
    boolean podmanWorks();

    /** Checks the internal network and the allowlist proxy from a short-lived container of {@code image}. */
    EgressCheck checkEgress(
            String image, String networkName, String proxyUrl, String allowedHost, String deniedHost);
}
