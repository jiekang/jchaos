package jchaos.recovery.reconcile;

import java.util.Locale;

/**
 * The rows of the table of architecture 3.4.4 ("GitHub reconciliation cases"), in the order of the table. The number is
 * the position in the table; {@link #restricted()} rows push, open a PR, review, merge or tag, so stage mode skips them
 * (3.4.3 step 7, 3.5.4).
 */
public enum ReconcileRow {
    /** 1: {@code AUTHORING} with a {@code READY} result, no branch on GitHub: push (restore the intake ref or requeue first). */
    AUTHOR_PUSH(1, true),
    /** 2: a {@code READY} result, the branch exists at {@code head_sha}, no PR: open the PR. */
    AUTHOR_OPEN_PR(2, true),
    /** 3: a {@code READY} result, branch and PR exist: record {@code branch} and {@code pr_number}, set {@code pr_open}. */
    AUTHOR_ADOPT_PR(3, true),
    /** 4: the remote branch head differs from {@code head_sha}: the result is stale and the author job runs again. */
    STALE_BRANCH(4, true),
    /** 5: a candidate without {@code issue_number} whose issue exists: adopt it. */
    ISSUE_ADOPT(5, false),
    /** 6: a candidate without {@code issue_number} and no issue: create it. */
    ISSUE_CREATE(6, false),
    /** 7: the PR of a candidate is merged: record the merge, close the issue, delete the branch. */
    MERGE_RECORDED(7, true),
    /** 8: {@code MERGING} and the PR is still open: back to {@code REVIEWING}, the merge train evaluates the gates again. */
    MERGE_PENDING(8, true),
    /** 9: the review is on the PR but not recorded: record it and do not post again. */
    REVIEW_RECORDED(9, true),
    /** 10: release branch intent, no result, branch absent: push at {@code base_sha}. */
    RELEASE_BRANCH_PUSH(10, true),
    /** 11: release branch intent, no result, branch at {@code base_sha}: record it. */
    RELEASE_BRANCH_RECORD(11, true),
    /** 12: release branch intent, no result, branch at another commit: alert and do nothing. */
    RELEASE_BRANCH_CONFLICT(12, true),
    /** 13: release tag intent, tag absent: create and push it if the job and the CI run succeeded. */
    TAG_CREATE(13, true),
    /** 14: release tag intent, tag at {@code base_sha}: record it and finish the release. */
    TAG_RECORD(14, true),
    /** 15: release tag intent, tag at another commit: record {@code tag_conflict}. */
    TAG_CONFLICT(15, true),
    /** 16: {@code release_bump} intent, branch absent: push it and open the PR. */
    BUMP_PUSH(16, true),
    /** 17: {@code release_bump} intent, branch exists, no PR: open the PR. */
    BUMP_OPEN_PR(17, true),
    /** 18: {@code release_bump} intent, branch and PR exist: record them. */
    BUMP_RECORD(18, true),
    /** 19: a {@code CI_UNRELATED} fix result is processed but the retrigger commit is not on the branch (or not recorded). */
    RETRIGGER(19, true),
    /** 20: the {@code status:*} labels differ from SQLite: SQLite wins. */
    LABELS(20, false);

    private final int number;
    private final boolean restricted;

    ReconcileRow(int number, boolean restricted) {
        this.number = number;
        this.restricted = restricted;
    }

    /** The position in the table of 3.4.4, from 1. */
    public int number() {
        return number;
    }

    /** Whether the row pushes, opens a PR, reviews, merges or tags: stage mode skips it. */
    public boolean restricted() {
        return restricted;
    }

    /** The lower-case name, for events. */
    public String wire() {
        return name().toLowerCase(Locale.ROOT);
    }
}
