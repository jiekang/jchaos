package jchaos.store;

import jchaos.model.CandidateStatus;
import jchaos.model.TriageVerdict;

/**
 * A partial update of a {@code candidates} row, for {@link StateWriter#updateCandidate}. {@code updated_at} is set by
 * the store. Every setter returns {@code this}.
 */
public final class CandidatePatch extends ColumnPatch<CandidatePatch.Column> {

    /** The patchable columns. {@code bug_id}, {@code upstream_commit} and the timestamps are not patchable. */
    public enum Column {
        TITLE,
        SECURITY,
        TRIAGE_VERDICT,
        TRIAGE_REASON,
        STATUS,
        ISSUE_NUMBER,
        BRANCH,
        PR_NUMBER,
        CI_RETRIGGERS,
        PREREQUISITE_EPOCH,
        FAILURE_REASON,
        MERGE_COMMIT
    }

    private CandidatePatch() {
        super(Column.class);
    }

    public static CandidatePatch create() {
        return new CandidatePatch();
    }

    public static CandidatePatch status(CandidateStatus status) {
        return create().setStatus(status);
    }

    public CandidatePatch setTitle(String title) {
        put(Column.TITLE, title);
        return this;
    }

    public CandidatePatch setSecurity(boolean security) {
        put(Column.SECURITY, security);
        return this;
    }

    public CandidatePatch setTriage(TriageVerdict verdict, String reason) {
        put(Column.TRIAGE_VERDICT, verdict);
        put(Column.TRIAGE_REASON, reason);
        return this;
    }

    public CandidatePatch setStatus(CandidateStatus status) {
        put(Column.STATUS, status);
        return this;
    }

    public CandidatePatch setIssueNumber(int issueNumber) {
        put(Column.ISSUE_NUMBER, issueNumber);
        return this;
    }

    public CandidatePatch setBranch(String branch) {
        put(Column.BRANCH, branch);
        return this;
    }

    public CandidatePatch clearBranch() {
        clear(Column.BRANCH);
        return this;
    }

    public CandidatePatch setPrNumber(int prNumber) {
        put(Column.PR_NUMBER, prNumber);
        return this;
    }

    public CandidatePatch clearPrNumber() {
        clear(Column.PR_NUMBER);
        return this;
    }

    public CandidatePatch setCiRetriggers(int ciRetriggers) {
        put(Column.CI_RETRIGGERS, ciRetriggers);
        return this;
    }

    public CandidatePatch setPrerequisiteEpoch(int prerequisiteEpoch) {
        put(Column.PREREQUISITE_EPOCH, prerequisiteEpoch);
        return this;
    }

    public CandidatePatch setFailureReason(String failureReason) {
        put(Column.FAILURE_REASON, failureReason);
        return this;
    }

    public CandidatePatch setMergeCommit(String mergeCommit) {
        put(Column.MERGE_COMMIT, mergeCommit);
        return this;
    }
}
