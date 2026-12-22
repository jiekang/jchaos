package jchaos.recovery.reconcile;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.PullSnapshot;
import jchaos.github.RerunResult;
import jchaos.github.ReviewSnapshot;
import jchaos.github.WorkflowRun;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.recovery.RecoveryWorld;
import jchaos.release.BumpState;
import jchaos.release.ReleaseRecord;
import jchaos.release.ReleaseState;
import jchaos.result.JobContract;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Intent;
import jchaos.store.Job;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP6.2: one test per row of the table of architecture 3.4.4, over real SQLite, a real mirror and supervisor, and the
 * recording fake of GitHub that the test seeds with what a crashed daemon left behind. The names say the row.
 */
class GitHubReconcilerTest {

    private static final String BUG = "JDK-8212345";
    private static final int ISSUE = 41;
    private static final int PR = 42;
    private static final String TAG = "jdk-11.0.34-ga";
    private static final String OTHER = "f".repeat(40);

    @TempDir
    Path tmp;

    RecoveryWorld world;

    @AfterEach
    void tearDown() {
        world.close();
    }

    private RecoveryWorld production() {
        world = new RecoveryWorld(tmp, Map.of("jchaos.release.schedule", "2027-01-19=11.0.34"));
        return world;
    }

    // ---- seeding

    private void issueOf(int number, CandidateStatus status) {
        world.gateway.seedIssue(new IssueSnapshot(
                number, "[backport] " + BUG + ": A fix", "body", true, Set.of(Labels.BACKPORT, status.label()), world.clock.instant()));
    }

    private void candidate(CandidateStatus status) {
        world.candidate(BUG, "A fix", world.baseSha, status, ISSUE);
        issueOf(ISSUE, status);
    }

    private void withPr(String branch, int pr) {
        world.store.run(Durability.NORMAL, w ->
                w.updateCandidate(BUG, Optional.empty(), CandidatePatch.create().setBranch(branch).setPrNumber(pr)));
    }

    private PullSnapshot pull(int number, String branch, String head, boolean open, boolean merged) {
        return new PullSnapshot(
                number, "Backport " + BUG, Markers.render(new Markers.BackportMarker(BUG, world.baseSha)), branch, head, "master",
                open, merged, merged ? Optional.of("a".repeat(40)) : Optional.empty(), Set.of(), world.clock.instant());
    }

    /** An {@code AUTHORING} candidate whose author job succeeded: the intake ref is in the mirror. Returns the head sha. */
    private String authored() {
        candidate(CandidateStatus.AUTHORING);
        world.podman.script = RecoveryWorld.authorCommits(BUG);
        world.launchAuthor(BUG, "backport/tmp");
        world.supervisor.tick();
        return JobContract.parseResult(authorJob().resultJson().orElseThrow()).headSha().orElseThrow();
    }

    private Job authorJob() {
        Job job = world.store.latestJob(BUG, JobKind.AUTHOR).orElseThrow();
        assertThat(job.state()).isIn(JobState.SUCCEEDED, JobState.QUEUED);
        return job;
    }

    private String branch() {
        return world.resultProcessor.branchFor(world.store.candidate(BUG).orElseThrow());
    }

    private Candidate cand() {
        return world.store.candidate(BUG).orElseThrow();
    }

    private ReconcileReport reconcile() {
        return world.reconciler.reconcile();
    }

    private List<Event> events(String type) {
        return world.store.eventsByType(type, 0, 100);
    }

    private static String reviewResult(String head) {
        return """
                {"schema":"jchaos.result.v1","kind":"review","bug_id":"%s","outcome":"APPROVE","head_sha":"%s",
                 "summary":"Looks good","findings":[],"tests":{"status":"pass"}}""".formatted(BUG, head);
    }

    // ---- rows 1 to 4: the author result

    @Test
    void row01_aReadyResultWithoutABranchIsPushedAndTheIntakeRefIsRestoredFirst() {
        production();
        String head = authored();
        String branch = branch();

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.AUTHOR_PUSH)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).containsExactly(branch);
        assertThat(world.gateway.remoteBranchesMap).containsEntry(branch, head);
        assertThat(cand().prNumber()).isPresent();
        assertThat(cand().branch()).contains(branch);
        assertThat(world.gateway.pulls()).hasSize(1);
    }

    @Test
    void row01_aMissingIntakeRefIsFetchedFromTheBundle() {
        production();
        authored();
        String id = authorJob().jobId();
        jchaos.fakes.GitFixture.git(world.home.resolve("mirror.git"), "update-ref", "-d", jchaos.git.IntakeRepository.mirrorRef(id));

        reconcile();

        assertThat(world.mirror.resolve(jchaos.git.IntakeRepository.mirrorRef(id))).isPresent();
        assertThat(world.gateway.pushedBranches).hasSize(1);
    }

    @Test
    void row01_aMissingBundleRequeuesTheAuthorJobWithoutConsumingAnAttempt() throws Exception {
        production();
        authored();
        Job job = authorJob();
        jchaos.fakes.GitFixture.git(world.home.resolve("mirror.git"), "update-ref", "-d", jchaos.git.IntakeRepository.mirrorRef(job.jobId()));
        java.nio.file.Files.delete(world.home.resolve("jobs").resolve(job.jobId()).resolve("result.bundle"));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.AUTHOR_PUSH)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).isEmpty();
        Job after = world.store.job(job.jobId()).orElseThrow();
        assertThat(after.state()).isEqualTo(JobState.QUEUED);
        assertThat(after.attempt()).isEqualTo(job.attempt());
    }

    @Test
    void row02_aBranchAtTheHeadWithoutAPrGetsItsPr() {
        production();
        String head = authored();
        world.gateway.remoteBranchesMap.put(branch(), head);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.AUTHOR_OPEN_PR)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).isEmpty();
        assertThat(world.gateway.pulls()).hasSize(1);
        assertThat(cand().prNumber()).isPresent();
    }

    @Test
    void row03_aBranchAndAPrAreRecordedWithoutCreatingAnything() {
        production();
        String head = authored();
        world.gateway.remoteBranchesMap.put(branch(), head);
        world.gateway.seedPull(pull(PR, branch(), head, true, false));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.AUTHOR_ADOPT_PR)).isEqualTo(1);
        assertThat(world.gateway.pulls()).hasSize(1);
        assertThat(cand().prNumber().getAsInt()).isEqualTo(PR);
        assertThat(cand().branch()).contains(branch());
        assertThat(cand().status()).isIn(CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING);
    }

    @Test
    void row04_aBranchAtAnotherCommitIsStaleAndTheJobRunsAgainOnAFreshBranchName() {
        production();
        authored();
        String first = branch();
        world.gateway.remoteBranchesMap.put(first, OTHER);
        Job job = authorJob();

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.STALE_BRANCH)).isEqualTo(1);
        assertThat(world.gateway.remoteBranchesMap).containsEntry(first, OTHER);
        assertThat(world.gateway.pushedBranches).isEmpty();
        Job after = world.store.job(job.jobId()).orElseThrow();
        assertThat(after.state()).isEqualTo(JobState.QUEUED);
        assertThat(after.attempt()).isEqualTo(job.attempt());
        assertThat(branch()).isEqualTo(first + "-r1");
        assertThat(cand().status()).isEqualTo(CandidateStatus.AUTHORING);
    }

    // ---- rows 5 and 6: the issue

    @Test
    void row05_anExistingIssueIsAdopted() {
        production();
        world.candidate(BUG, "A fix", world.baseSha, CandidateStatus.QUEUED, null);
        world.gateway.seedIssue(new IssueSnapshot(
                7, "[backport] " + BUG + ": A fix",
                "body\n" + Markers.render(new Markers.BackportMarker(BUG, world.baseSha)),
                true, Set.of(Labels.BACKPORT, CandidateStatus.QUEUED.label()), world.clock.instant()));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.ISSUE_ADOPT)).isEqualTo(1);
        assertThat(cand().issueNumber().getAsInt()).isEqualTo(7);
        assertThat(world.gateway.issues()).hasSize(1);
    }

    @Test
    void row06_aMissingIssueIsCreated() {
        production();
        world.candidate(BUG, "A fix", world.baseSha, CandidateStatus.QUEUED, null);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.ISSUE_CREATE)).isEqualTo(1);
        assertThat(world.gateway.issues()).hasSize(1);
        assertThat(cand().issueNumber()).isPresent();
    }

    // ---- rows 7 and 8: merging

    @Test
    void row07_aMergedPrIsRecordedTheIssueClosedAndTheBranchDeleted() {
        production();
        candidate(CandidateStatus.MERGING);
        withPr("backport/x", PR);
        world.gateway.seedPull(pull(PR, "backport/x", world.baseSha, false, true));
        world.gateway.remoteBranchesMap.put("backport/x", world.baseSha);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.MERGE_RECORDED)).isEqualTo(1);
        Candidate merged = cand();
        assertThat(merged.status()).isEqualTo(CandidateStatus.MERGED);
        assertThat(merged.mergeCommit()).contains("a".repeat(40));
        assertThat(world.gateway.issues().get(ISSUE).open()).isFalse();
        assertThat(world.gateway.issues().get(ISSUE).labels()).contains("status:merged");
        assertThat(world.gateway.deletedBranches).containsExactly("backport/x");
    }

    @Test
    void row07_aMergedPrIsRecordedInEveryStateThatHasAPrBecauseTheTrainDoesNotSetMerging() {
        production();
        candidate(CandidateStatus.REVIEWING);
        withPr("backport/x", PR);
        world.gateway.seedPull(pull(PR, "backport/x", world.baseSha, false, true));

        reconcile();

        assertThat(cand().status()).isEqualTo(CandidateStatus.MERGED);
    }

    @Test
    void row08_anOpenPrOfAMergingCandidateGoesBackToTheMergeTrain() {
        production();
        candidate(CandidateStatus.MERGING);
        withPr("backport/x", PR);
        world.gateway.seedPull(pull(PR, "backport/x", world.baseSha, true, false));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.MERGE_PENDING)).isEqualTo(1);
        assertThat(cand().status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(world.gateway.mergedPulls).isEmpty();
    }

    // ---- row 9: the review

    @Test
    void row09_aReviewOnThePrIsRecordedAndNotPostedAgain() {
        production();
        candidate(CandidateStatus.REVIEWING);
        withPr("backport/x", PR);
        world.gateway.seedPull(pull(PR, "backport/x", world.baseSha, true, false));
        String id = world.job(BUG, JobKind.REVIEW, JobState.SUCCEEDED, reviewResult(world.baseSha));
        world.gateway.seedReview(PR, new ReviewSnapshot(900, world.gateway.authenticatedLogin(), world.baseSha, "review"));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.REVIEW_RECORDED)).isEqualTo(1);
        assertThat(events(EventTypes.REVIEW_POSTED)).hasSize(1);
        assertThat(events(EventTypes.REVIEW_POSTED).getFirst().jobId()).contains(id);
        assertThat(world.gateway.postedReviews).isEmpty();
        assertThat(reconcile().count(ReconcileRow.REVIEW_RECORDED)).isZero();
    }

    // ---- rows 10 to 12: the release branch

    private String releaseBranch() {
        return "release/" + TAG + "-" + world.baseSha.substring(0, 12);
    }

    private void releaseBranchIntent() {
        Intent.begin(world.store, "push_branch", releaseBranch() + ":" + world.baseSha, Optional.of(TAG), Optional.empty());
    }

    @Test
    void row10_anAbsentReleaseBranchIsPushedAtTheRecordedBaseAndTheCutIsFinished() {
        production();
        releaseBranchIntent();

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.RELEASE_BRANCH_PUSH)).isEqualTo(1);
        assertThat(world.gateway.remoteBranchesMap).containsEntry(releaseBranch(), world.baseSha);
        ReleaseRecord record = world.releases.readReleaseRecord(TAG).orElseThrow();
        assertThat(record.state()).isEqualTo(ReleaseState.VERIFYING);
        assertThat(record.baseSha()).isEqualTo(world.baseSha);
        assertThat(world.store.activeJob(TAG, JobKind.RELEASE)).isPresent();
        assertThat(world.store.openIntents()).isEmpty();
    }

    @Test
    void row11_aReleaseBranchAtTheBaseIsRecorded() {
        production();
        releaseBranchIntent();
        world.gateway.remoteBranchesMap.put(releaseBranch(), world.baseSha);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.RELEASE_BRANCH_RECORD)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).isEmpty();
        assertThat(world.releases.readReleaseRecord(TAG).orElseThrow().state()).isEqualTo(ReleaseState.VERIFYING);
        assertThat(world.store.activeJob(TAG, JobKind.RELEASE)).isPresent();
    }

    @Test
    void row12_aReleaseBranchAtAnotherCommitRaisesAnAlertAndChangesNothing() {
        production();
        releaseBranchIntent();
        world.gateway.remoteBranchesMap.put(releaseBranch(), OTHER);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.RELEASE_BRANCH_CONFLICT)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).isEmpty();
        assertThat(world.gateway.remoteBranchesMap).containsEntry(releaseBranch(), OTHER);
        assertThat(world.releases.readReleaseRecord(TAG)).isEmpty();
        assertThat(events(EventTypes.ALERT_RAISED)).hasSize(1);
    }

    // ---- rows 13 to 15: the release tag

    private void verifying() {
        world.releases.saveReleaseRecord(
                TAG, new ReleaseRecord(ReleaseState.VERIFYING, releaseBranch(), world.baseSha, null, null, null));
        Intent.begin(world.store, "push_tag", TAG, Optional.of(TAG), Optional.empty());
    }

    @Test
    void row13_anAbsentTagIsCreatedAndPushedWhenTheJobAndTheCiRunSucceeded() {
        production();
        verifying();
        world.job(TAG, JobKind.RELEASE, JobState.SUCCEEDED, null);
        world.gateway.workflowRunsMap.put(world.baseSha, List.of(new WorkflowRun(
                3001, "CI", world.baseSha, releaseBranch(), "completed", Optional.of("success"), world.clock.instant())));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.TAG_CREATE)).isEqualTo(1);
        assertThat(world.gateway.pushedTags).containsExactly(TAG);
        assertThat(world.mirror.resolve("refs/tags/" + TAG)).isPresent();
        assertThat(world.releases.readReleaseRecord(TAG).orElseThrow().state()).isEqualTo(ReleaseState.TAGGED);
    }

    @Test
    void row13_noTagIsCreatedWhenTheCiRunFailed() {
        production();
        verifying();
        world.gateway.rerunResult = RerunResult.NOT_RERUNNABLE;
        world.job(TAG, JobKind.RELEASE, JobState.SUCCEEDED, null);
        world.gateway.workflowRunsMap.put(world.baseSha, List.of(new WorkflowRun(
                3001, "CI", world.baseSha, releaseBranch(), "completed", Optional.of("failure"), world.clock.instant())));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.TAG_CREATE)).isZero();
        assertThat(world.gateway.pushedTags).isEmpty();
        assertThat(world.releases.readReleaseRecord(TAG).orElseThrow().state()).isEqualTo(ReleaseState.VERIFICATION_FAILED);
    }

    @Test
    void row14_aTagAtTheBaseFinishesTheRelease() {
        production();
        verifying();
        world.gateway.remoteTagsMap.put(TAG, world.baseSha);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.TAG_RECORD)).isEqualTo(1);
        assertThat(world.gateway.pushedTags).isEmpty();
        ReleaseRecord record = world.releases.readReleaseRecord(TAG).orElseThrow();
        assertThat(record.state()).isEqualTo(ReleaseState.TAGGED);
        assertThat(record.tag()).isEqualTo(TAG);
        assertThat(world.store.openIntents()).isEmpty();
    }

    @Test
    void row15_aTagAtAnotherCommitIsATagConflictAndNothingMoves() {
        production();
        verifying();
        world.gateway.remoteTagsMap.put(TAG, OTHER);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.TAG_CONFLICT)).isEqualTo(1);
        assertThat(world.gateway.pushedTags).isEmpty();
        assertThat(world.gateway.remoteTagsMap).containsEntry(TAG, OTHER);
        assertThat(world.releases.readReleaseRecord(TAG).orElseThrow().state()).isEqualTo(ReleaseState.TAG_CONFLICT);
        assertThat(events(EventTypes.TAG_CONFLICT)).hasSize(1);
    }

    // ---- rows 16 to 18: the version bump

    private static final String BUMP_BRANCH = "release-prep/11.0.34";

    private String bumpIntent() {
        String sha = world.mirror.createFileEditCommit(world.baseSha, Map.of("src/Main.java", "class Main {}\n"), "Release prep: 11.0.34");
        Intent.begin(world.store, "push_branch", BUMP_BRANCH + ":" + sha, Optional.of(TAG), Optional.empty());
        return sha;
    }

    @Test
    void row16_anAbsentBumpBranchIsPushedAndItsPrOpened() {
        production();
        String sha = bumpIntent();

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.BUMP_PUSH)).isEqualTo(1);
        assertThat(world.gateway.remoteBranchesMap).containsEntry(BUMP_BRANCH, sha);
        assertThat(world.gateway.pulls()).hasSize(1);
        assertThat(world.bumps.readBumpRecord(TAG).orElseThrow().state()).isEqualTo(BumpState.OPENED);
    }

    @Test
    void row17_aBumpBranchWithoutAPrGetsItsPr() {
        production();
        String sha = bumpIntent();
        world.gateway.remoteBranchesMap.put(BUMP_BRANCH, sha);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.BUMP_OPEN_PR)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).isEmpty();
        assertThat(world.gateway.pulls()).hasSize(1);
        assertThat(world.bumps.readBumpRecord(TAG).orElseThrow().bumpPr()).isNotNull();
    }

    @Test
    void row18_aBumpBranchAndPrAreRecordedWithoutCreatingAnything() {
        production();
        String sha = bumpIntent();
        world.gateway.remoteBranchesMap.put(BUMP_BRANCH, sha);
        world.gateway.seedPull(pull(PR, BUMP_BRANCH, sha, true, false));

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.BUMP_RECORD)).isEqualTo(1);
        assertThat(world.gateway.pulls()).hasSize(1);
        assertThat(world.bumps.readBumpRecord(TAG).orElseThrow().bumpPr()).isEqualTo(PR);
    }

    // ---- row 19: the CI retrigger

    private static final String UNRELATED = """
            {"schema":"jchaos.result.v1","kind":"fix","bug_id":"JDK-8212345","outcome":"CI_UNRELATED","summary":"Flaky"}""";

    /** A {@code FIXING} candidate with a processed {@code CI_UNRELATED} fix job whose push of {@code retrigger} was recorded. */
    private String fixing(String remoteTip) {
        candidate(CandidateStatus.FIXING);
        withPr("backport/x", PR);
        world.gateway.seedPull(pull(PR, "backport/x", world.baseSha, true, false));
        world.gateway.remoteBranchesMap.put("backport/x", remoteTip);
        String retrigger = world.mirror.createEmptyCommit(world.baseSha, "Retrigger CI\n\nAssisted-by: IBM Bob");
        String id = world.job(BUG, JobKind.FIX, JobState.SUCCEEDED, UNRELATED);
        Intent.begin(world.store, "push_branch", "backport/x:" + retrigger, Optional.of(BUG), Optional.of(id));
        return retrigger;
    }

    @Test
    void row19_aRecordedRetriggerCommitThatIsNotOnTheBranchIsPushedAndCounted() {
        production();
        String retrigger = fixing(world.baseSha);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.RETRIGGER)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).containsExactly("backport/x");
        assertThat(world.gateway.remoteBranchesMap).containsEntry("backport/x", retrigger);
        assertThat(cand().ciRetriggers()).isEqualTo(1);
        assertThat(cand().status()).isEqualTo(CandidateStatus.PR_OPEN);
    }

    @Test
    void row19_aRetriggerCommitAlreadyOnTheBranchIsOnlyRecorded() {
        production();
        String retrigger = fixing(world.baseSha);
        world.gateway.remoteBranchesMap.put("backport/x", retrigger);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.RETRIGGER)).isEqualTo(1);
        assertThat(world.gateway.pushedBranches).isEmpty();
        assertThat(world.gateway.remoteBranchesMap).containsEntry("backport/x", retrigger);
        assertThat(cand().ciRetriggers()).isEqualTo(1);
        assertThat(cand().status()).isEqualTo(CandidateStatus.PR_OPEN);
    }

    // ---- row 20: labels

    @Test
    void row20_aStatusLabelThatDiffersFromSqliteIsRewritten() {
        production();
        world.candidate(BUG, "A fix", world.baseSha, CandidateStatus.QUEUED, ISSUE);
        issueOf(ISSUE, CandidateStatus.AUTHORING);

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.LABELS)).isEqualTo(1);
        assertThat(world.gateway.issues().get(ISSUE).labels()).contains(CandidateStatus.QUEUED.label())
                .doesNotContain(CandidateStatus.AUTHORING.label());
        assertThat(reconcile().count(ReconcileRow.LABELS)).isZero();
    }

    // ---- modes and repetition

    @Test
    void stageModeSkipsEveryRowThatPushesOpensAPrReviewsMergesOrTagsButNotTheIssueAndLabelRows() {
        world = new RecoveryWorld(tmp, Map.of("jchaos.mode", "stage", "jchaos.release.schedule", "2027-01-19=11.0.34"));
        authored();
        world.candidate("JDK-8212346", "Another", world.baseSha, CandidateStatus.QUEUED, null);
        releaseBranchIntent();
        bumpIntent();

        ReconcileReport report = reconcile();

        assertThat(report.count(ReconcileRow.ISSUE_CREATE)).isEqualTo(1);
        assertThat(report.counts().keySet()).allSatisfy(name -> assertThat(ReconcileRow.valueOf(name.toUpperCase()).restricted()).isFalse());
        assertThat(world.gateway.pushedBranches).isEmpty();
        assertThat(world.gateway.pulls()).isEmpty();
        assertThat(world.releases.readReleaseRecord(TAG)).isEmpty();
        assertThat(cand().status()).isEqualTo(CandidateStatus.AUTHORING);
    }

    @Test
    void aSecondRunRightAfterTheFirstChangesNothing() {
        production();
        authored();
        world.candidate("JDK-8212346", "Another", world.baseSha, CandidateStatus.QUEUED, null);
        releaseBranchIntent();

        ReconcileReport first = reconcile();
        ReconcileReport second = reconcile();

        assertThat(first.total()).isPositive();
        assertThat(second.total()).isZero();
        assertThat(second.failures()).isZero();
    }
}
