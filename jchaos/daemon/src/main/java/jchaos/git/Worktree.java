package jchaos.git;

import java.nio.file.Path;
import java.util.List;

/**
 * A provisioned workspace of one job.
 *
 * <p>{@code mounts} lists every bind mount the workspace needs: the worktree at {@code /workspace} and, while worktrees
 * share the mirror's object store, the mirror's admin directory. If that layout does not work under Podman, reference
 * clones replace worktrees inside {@link MirrorManager} and callers see only a different {@code mounts} list
 * (implementation guide, risk "worktree mount layout").
 *
 * @param jobId   the owning job
 * @param path    the worktree directory on the host, {@code $JCHAOS_HOME/worktrees/<job_id>}
 * @param baseSha the commit the worktree was created at
 * @param mounts  the mounts that make the workspace usable in a container
 */
public record Worktree(String jobId, Path path, String baseSha, List<Mount> mounts) {

    public Worktree {
        mounts = List.copyOf(mounts);
    }
}
