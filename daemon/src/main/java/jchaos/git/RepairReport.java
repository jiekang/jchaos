package jchaos.git;

import java.util.List;

/**
 * What the mirror repair of the recovery pass did (architecture 3.4.3 step 1, section 9).
 *
 * @param staleLocksRemoved lock files removed
 * @param worktreesPruned   whether {@code git worktree prune} ran
 * @param fsckProblems      the lines {@code git fsck} reported, empty when healthy
 * @param recloned          whether the mirror was corrupt and was cloned again
 */
public record RepairReport(int staleLocksRemoved, boolean worktreesPruned, List<String> fsckProblems, boolean recloned) {

    public RepairReport {
        fsckProblems = List.copyOf(fsckProblems);
    }
}
