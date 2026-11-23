package jchaos.podman;

import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 * @param mounts         the bind mounts: worktree, job directory, ccache, skills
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

    public ContainerSpec {
        mounts = List.copyOf(mounts);
        env = Map.copyOf(env);
        if (kind == JobKind.RELEASE && (passBobApiKey || network.isPresent())) {
            throw new IllegalArgumentException("a release container gets no secret and no network");
        }
    }
}
