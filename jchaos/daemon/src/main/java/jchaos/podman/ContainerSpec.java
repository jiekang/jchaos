package jchaos.podman;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import jchaos.git.Mount;
import jchaos.model.JobKind;

/**
 * Everything the daemon decides about one container (architecture 7.2). {@link PodmanClient} turns it into the exact
 * {@code podman run} argument list, which golden tests pin for every kind.
 *
 * @param name           the container name, {@code jchaos-<job_id>}
 * @param image          {@code jchaos-agent:<image.tag>}, never {@code latest}
 * @param jobId          label {@code jchaos.job_id}
 * @param bugId          label {@code jchaos.bug_id}: the candidate or the release tag
 * @param kind           label {@code jchaos.kind}
 * @param mounts         the bind mounts: worktree, job directory, ccache (the skills are baked into the image, not mounted)
 * @param env            non-secret environment, for example {@code JOBS}, {@code JOB_KIND}, the proxy variables
 * @param network        the Podman network, or empty for {@code --network none} (the {@code release} kind)
 * @param passBobApiKey  whether to pass {@code BOB_API_KEY}: true for every kind except {@code release}. The value is
 *                       taken from the daemon's environment by name ({@code --env BOB_API_KEY}) and never appears on
 *                       the command line
 * @param cpus           {@code --cpus}
 * @param memoryGb       {@code --memory}, in GB
 * @param pidsLimit      {@code --pids-limit}
 */
public record ContainerSpec(
        String name,
        String image,
        String jobId,
        String bugId,
        JobKind kind,
        List<Mount> mounts,
        Map<String, String> env,
        Optional<String> network,
        boolean passBobApiKey,
        int cpus,
        int memoryGb,
        int pidsLimit) {

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    private static final Pattern IMAGE = Pattern.compile("[a-z0-9][a-z0-9._/-]*:[A-Za-z0-9_][A-Za-z0-9_.-]*");
    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern DIGITS = Pattern.compile("[0-9]+");
    private static final Pattern SAFE_VALUE = Pattern.compile("[^\\p{Cntrl}]*");
    /** Names the daemon sets itself: a caller cannot pass a credential as a plain value. */
    private static final List<String> RESERVED_ENV = List.of(
            "BOB_API_KEY",
            "GITHUB_API_KEY",
            "GITHUB_APP_CLIENT_ID",
            "GITHUB_APP_INSTALLATION_ID",
            "GITHUB_APP_PRIVATE_KEY_FILE");
    /** The client always sets {@code HOME} itself, so the argument list has no second, overriding entry. */
    static final String HOME = "HOME";

    public ContainerSpec {
        mounts = List.copyOf(mounts);
        env = Map.copyOf(env);
        require(NAME, name, "container name");
        require(IMAGE, image, "image");
        if (image.endsWith(":latest")) {
            throw new IllegalArgumentException("the image must be name:tag and never latest");
        }
        require(SAFE_VALUE, jobId, "job id");
        require(SAFE_VALUE, bugId, "bug id");
        for (Mount mount : mounts) {
            String host = mount.hostPath().toString();
            String inside = mount.containerPath();
            // ':' and ',' separate the fields and options of --volume. (A regex with '.' would miss one after a newline.)
            if (!mount.hostPath().isAbsolute() || !inside.startsWith("/")
                    || !isPlainPath(host) || !isPlainPath(inside)) {
                throw new IllegalArgumentException("not a valid bind mount");
            }
        }
        env.forEach((key, value) -> {
            require(ENV_NAME, key, "environment variable name");
            require(SAFE_VALUE, value, "environment variable value");
            if (RESERVED_ENV.contains(key)) {
                throw new IllegalArgumentException(key + " is passed only as a secret");
            }
            if (key.equals(HOME)) {
                throw new IllegalArgumentException("HOME is set by the client");
            }
        });
        // JOBS reaches release.sh and make: digits only.
        if (env.containsKey("JOBS") && !DIGITS.matcher(env.get("JOBS")).matches()) {
            throw new IllegalArgumentException("JOBS must be digits only");
        }
        network.ifPresent(n -> require(NAME, n, "network name"));
        if (cpus < 1 || memoryGb < 1 || pidsLimit < 1) {
            throw new IllegalArgumentException("limits must be positive");
        }
        if (kind == JobKind.RELEASE && (passBobApiKey || network.isPresent())) {
            throw new IllegalArgumentException("a release container gets no secret and no network");
        }
    }

    private static boolean isPlainPath(String path) {
        return SAFE_VALUE.matcher(path).matches() && path.indexOf(':') < 0 && path.indexOf(',') < 0;
    }

    private static void require(Pattern pattern, String value, String what) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("invalid " + what);
        }
    }
}
