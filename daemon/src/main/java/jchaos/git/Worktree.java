package jchaos.git;

import java.nio.file.Path;
import java.util.List;

/**
 * A provisioned workspace of one job.
 *
 * <p>{@code mounts} lists every bind mount the workspace needs: the workspace at {@code /workspace/jdk} and the mirror's
 * object store, read-only, at its host path (the workspace is a reference clone of the mirror, see architecture 9.2).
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
