package jchaos.podman;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * Rootless Podman, through {@code ProcessRunner} only (architecture 7.2). Every call has a timeout. The daemon's
 * {@code BOB_API_KEY} is handed to {@code podman run} through the environment of the {@code podman} process and named
 * on the command line as {@code --env BOB_API_KEY}, so the value is never visible in a process listing.
 *
 * <p><b>It is visible in {@code podman inspect}, though</b> ({@code Config.Env} shows the value of
 * {@code --env BOB_API_KEY}). {@link #inspectJson} and {@link #saveLogs} therefore return and write redacted text only
 * (the credential variables blanked, the secret values masked).
 */
public interface PodmanClient {

    String LABEL_JOB_ID = "jchaos.job_id";
    String LABEL_BUG_ID = "jchaos.bug_id";
    String LABEL_KIND = "jchaos.kind";

    /** The image label that carries the Bob Shell version. */
    String LABEL_BOB_VERSION = "jchaos.bob-version";

    /** The repository of the agent image (architecture 7.1). */
    String AGENT_IMAGE_REPOSITORY = "jchaos-agent";

    /** The agent image of {@code jchaos.image.tag}: {@code jchaos-agent:<tag>}, never {@code latest} implicitly. */
    static String agentImage(String tag) {
        return AGENT_IMAGE_REPOSITORY + ":" + tag;
    }

    /** Starts the container detached and returns its id. */
    String run(ContainerSpec spec);

    /** The state of a container, or empty if it does not exist. */
    Optional<ContainerState> inspect(String containerNameOrId);

    /**
     * The {@code podman inspect} JSON with the secrets removed, for {@code jobs/<job_id>/inspect.json}. Empty if the
     * container is gone.
     */
    Optional<String> inspectJson(String containerNameOrId);

    /** {@code podman kill -s SIGKILL}. Idempotent: a container that is gone or stopped is not an error. */
    void kill(String containerNameOrId);

    /** {@code podman rm -f}. Idempotent. */
    void remove(String containerNameOrId);

    /**
     * Writes {@code podman logs} (stdout, then stderr) to {@code target}, for {@code container-stderr.log}, with the
     * secrets masked. The file is created with mode 0600 through a temporary file and a rename, so a symbolic link at
     * {@code target} is replaced, not followed.
     */
    void saveLogs(String containerNameOrId, Path target);

    /** The containers, running or not, that carry the {@code jchaos.job_id} label. */
    List<ContainerState> listJobContainers();

    /** Whether the image is present locally. */
    boolean imageExists(String image);

    /** One label of a local image, for example {@link #LABEL_BOB_VERSION}. */
    Optional<String> imageLabel(String image, String label);

    /** {@code podman info} succeeds: rootless Podman works. */
    boolean podmanWorks();

    /**
     * Checks the internal network and the allowlist proxy from short-lived containers of {@code image}, which must
     * contain {@code curl}. No container is started if the network is missing or not internal.
     *
     * @throws IllegalArgumentException for an image, network, host or proxy URL (http or https, no credentials) that is
     *                                  not well formed
     */
    EgressCheck checkEgress(
            String image, String networkName, String proxyUrl, String allowedHost, String deniedHost);
}
