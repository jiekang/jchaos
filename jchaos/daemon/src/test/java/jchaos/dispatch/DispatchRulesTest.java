package jchaos.dispatch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import jchaos.config.Mode;
import jchaos.dispatch.DispatchRules.Limits;
import jchaos.dispatch.DispatchRules.Queued;
import jchaos.dispatch.DispatchRules.Running;
import jchaos.dispatch.DispatchRules.Snapshot;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.store.Job;
import org.junit.jupiter.api.Test;

/** WP3.3: the six dispatch rules of architecture 5.3 as pure functions, alone and together. */
class DispatchRulesTest {

    private static final Instant NOW = Instant.parse("2026-03-01T10:00:00Z");
    private static final Limits DEFAULTS = new Limits(3, 2, 15);

    private int seq;

    // ---- builders

    private Job job(String bug, JobKind kind, JobState state) {
        int n = ++seq;
        return new Job(
                "job-%03d".formatted(n),
                bug,
                kind,
                "fp-" + n,
                state,
                1,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                NOW.minusSeconds(1000 - n),
                Optional.empty(),
                Optional.empty(),
                OptionalInt.empty(),
                Optional.empty(),
                Optional.empty());
    }

    private Job withNotBefore(Job job, Instant notBefore) {
        return new Job(
                job.jobId(),
                job.bugId(),
                job.kind(),
                job.triggerFingerprint(),
                job.state(),
                job.attempt(),
                job.containerId(),
                job.worktreePath(),
                job.leaseUntil(),
                Optional.of(notBefore),
                job.createdAt(),
                job.startedAt(),
                job.finishedAt(),
                job.exitCode(),
                job.failureReason(),
                job.resultJson());
    }

    private Queued queued(String bug, JobKind kind) {
        return queued(bug, kind, false, NOW.minus(Duration.ofDays(1)));
    }

    private Queued queued(String bug, JobKind kind, boolean security, Instant discoveredAt) {
        return new Queued(job(bug, kind, JobState.QUEUED), security, discoveredAt);
    }

    private Job running(String bug, JobKind kind) {
        return job(bug, kind, JobState.RUNNING);
    }

    private static Snapshot snapshot(Mode mode, Limits limits, int openPrs, List<Job> inFlight, List<Queued> queued) {
        return new Snapshot(mode, false, NOW, limits, openPrs, inFlight, queued);
    }

    private static Snapshot production(List<Job> inFlight, Queued... queued) {
        return snapshot(Mode.PRODUCTION, DEFAULTS, 0, inFlight, List.of(queued));
    }

    private static List<String> ids(List<Queued> selected) {
        return selected.stream().map(q -> q.job().jobId()).toList();
    }

    private static List<String> bugs(List<Queued> selected) {
        return selected.stream().map(q -> q.job().bugId()).toList();
    }

    // ---- rule 1: pause

    @Test
    void notPausedWithoutAnyPauseSignal() {
        assertThat(DispatchRules.isPaused(false, Optional.empty(), Optional.empty(), NOW))
                .isFalse();
        assertThat(DispatchRules.isPaused(false, Optional.of("false"), Optional.empty(), NOW))
                .isFalse();
    }

    @Test
    void thePauseFileAloneStopsDispatching() {
        assertThat(DispatchRules.isPaused(true, Optional.empty(), Optional.empty(), NOW))
                .isTrue();
        assertThat(DispatchRules.isPaused(true, Optional.of("false"), Optional.empty(), NOW))
                .isTrue();
    }

    @Test
    void theDispatchPausedKeyAloneStopsDispatching() {
        assertThat(DispatchRules.isPaused(false, Optional.of("true"), Optional.empty(), NOW))
                .isTrue();
    }

    @Test
    void pausedUntilStopsDispatchingOnlyWhileItIsInTheFuture() {
        Optional<String> later = Optional.of(NOW.plusSeconds(1).toString());
        Optional<String> same = Optional.of(NOW.toString());
        Optional<String> earlier = Optional.of(NOW.minusSeconds(1).toString());
        assertThat(DispatchRules.isPaused(false, Optional.empty(), later, NOW)).isTrue();
        assertThat(DispatchRules.isPaused(false, Optional.empty(), same, NOW)).isFalse();
        assertThat(DispatchRules.isPaused(false, Optional.empty(), earlier, NOW)).isFalse();
    }

    @Test
    void anEmptyPausedUntilIsNoPause() {
        assertThat(DispatchRules.isPaused(false, Optional.empty(), Optional.of(""), NOW))
                .isFalse();
        assertThat(DispatchRules.isPaused(false, Optional.empty(), Optional.of("  "), NOW))
                .isFalse();
    }

    @Test
    void aPausedUntilThatIsNotAnInstantFailsClosed() {
        assertThat(DispatchRules.isPaused(false, Optional.empty(), Optional.of("tomorrow"), NOW))
                .isTrue();
    }

    @Test
    void aPausedSnapshotSelectsNothing() {
        Snapshot paused = new Snapshot(
                Mode.PRODUCTION, true, NOW, DEFAULTS, 0, List.of(), List.of(queued("JDK-8000001", JobKind.TRIAGE)));
        assertThat(DispatchRules.select(paused)).isEmpty();
    }

    // ---- rule 1: stage mode

    @Test
    void stageModeAllowsOnlyTriage() {
        assertThat(DispatchRules.modeAllows(Mode.STAGE, JobKind.TRIAGE)).isTrue();
        for (JobKind kind : List.of(JobKind.AUTHOR, JobKind.REVIEW, JobKind.FIX, JobKind.CI_ASSESS, JobKind.RELEASE)) {
            assertThat(DispatchRules.modeAllows(Mode.STAGE, kind)).as(kind.name()).isFalse();
        }
    }

    @Test
    void productionModeAllowsEveryKind() {
        for (JobKind kind : JobKind.values()) {
            assertThat(DispatchRules.modeAllows(Mode.PRODUCTION, kind)).as(kind.name()).isTrue();
        }
    }

    @Test
    void stageModeSelectsOnlyTheTriageJobsOfAMixedQueue() {
        Queued author = queued("JDK-8000001", JobKind.AUTHOR);
        Queued review = queued("JDK-8000002", JobKind.REVIEW);
        Queued fix = queued("JDK-8000003", JobKind.FIX);
        Queued release = queued("v11.0.30", JobKind.RELEASE);
        Queued triage = queued("JDK-8000004", JobKind.TRIAGE);
        Snapshot stage = snapshot(Mode.STAGE, DEFAULTS, 0, List.of(), List.of(author, review, fix, release, triage));

        assertThat(ids(DispatchRules.select(stage))).containsExactly(triage.job().jobId());
    }

    // ---- rule 2: concurrency cap

    @Test
    void theTotalNeverExceedsMaxContainers() {
        Limits limits = new Limits(2, 2, 15);
        Snapshot snapshot = snapshot(
                Mode.PRODUCTION,
                limits,
                0,
                List.of(running("JDK-8000001", JobKind.AUTHOR)),
                List.of(
                        queued("JDK-8000002", JobKind.AUTHOR),
                        queued("JDK-8000003", JobKind.AUTHOR),
                        queued("JDK-8000004", JobKind.AUTHOR)));

        assertThat(DispatchRules.select(snapshot)).hasSize(1);
    }

    @Test
    void aFullHostStartsNothing() {
        Snapshot snapshot = production(
                List.of(
                        running("JDK-8000001", JobKind.AUTHOR),
                        running("JDK-8000002", JobKind.AUTHOR),
                        running("JDK-8000003", JobKind.REVIEW)),
                queued("JDK-8000004", JobKind.FIX));

        assertThat(DispatchRules.select(snapshot)).isEmpty();
    }

    @Test
    void lostAndInterruptedJobsHoldTheirBugButNotAContainer() {
        Limits limits = new Limits(1, 1, 15);
        Snapshot snapshot = snapshot(
                Mode.PRODUCTION,
                limits,
                0,
                List.of(
                        job("JDK-8000001", JobKind.AUTHOR, JobState.LOST),
                        job("JDK-8000002", JobKind.AUTHOR, JobState.INTERRUPTED)),
                List.of(
                        queued("JDK-8000001", JobKind.REVIEW),
                        queued("JDK-8000002", JobKind.REVIEW),
                        queued("JDK-8000003", JobKind.AUTHOR)));

        assertThat(bugs(DispatchRules.select(snapshot))).containsExactly("JDK-8000003");
    }

    @Test
    void theTriageCapLimitsTriageButNotOtherKinds() {
        Snapshot snapshot = production(
                List.of(running("JDK-8000001", JobKind.TRIAGE)),
                queued("JDK-8000002", JobKind.TRIAGE),
                queued("JDK-8000003", JobKind.TRIAGE),
                queued("JDK-8000004", JobKind.AUTHOR));

        // One triage runs, the cap is two: one more triage fits; the second queued triage would be the third.
        // The author comes after the triage jobs in priority order and takes the last of the three slots, if any.
        List<Queued> selected = DispatchRules.select(snapshot);
        assertThat(bugs(selected)).containsExactly("JDK-8000002", "JDK-8000004");
    }

    @Test
    void anAuthorStartsWhenTheTriageCapIsReached() {
        Snapshot snapshot = production(
                List.of(running("JDK-8000001", JobKind.TRIAGE), running("JDK-8000002", JobKind.TRIAGE)),
                queued("JDK-8000003", JobKind.TRIAGE),
                queued("JDK-8000004", JobKind.AUTHOR));

        assertThat(bugs(DispatchRules.select(snapshot))).containsExactly("JDK-8000004");
    }

    @Test
    void hasCapacityChecksTheTriageCapOnlyForTriage() {
        Running twoTriage = new Running(2, 2, 0);
        assertThat(DispatchRules.hasCapacity(JobKind.TRIAGE, twoTriage, false, DEFAULTS))
                .isFalse();
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, twoTriage, false, DEFAULTS))
                .isTrue();
        assertThat(DispatchRules.hasCapacity(JobKind.REVIEW, twoTriage, false, DEFAULTS))
                .isTrue();
    }

    @Test
    void hasCapacityKeepsTheLastSlotForReviewAndFixWhileOneIsActive() {
        Running twoAuthors = new Running(2, 0, 0);
        // Without a review or fix in sight the last slot is free for anything.
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, twoAuthors, false, DEFAULTS))
                .isTrue();
        assertThat(DispatchRules.hasCapacity(JobKind.TRIAGE, twoAuthors, false, DEFAULTS))
                .isTrue();
        // With one, only review and fix may take it.
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, twoAuthors, true, DEFAULTS))
                .isFalse();
        assertThat(DispatchRules.hasCapacity(JobKind.TRIAGE, twoAuthors, true, DEFAULTS))
                .isFalse();
        assertThat(DispatchRules.hasCapacity(JobKind.REVIEW, twoAuthors, true, DEFAULTS))
                .isTrue();
        assertThat(DispatchRules.hasCapacity(JobKind.FIX, twoAuthors, true, DEFAULTS))
                .isTrue();
        assertThat(DispatchRules.hasCapacity(JobKind.CI_ASSESS, twoAuthors, true, DEFAULTS))
                .isTrue();
    }

    @Test
    void aRunningCiAssessIsTheReservedSlotItself() {
        // One ci-assess runs: the other two slots are free for the other kinds, as with a review or a fix.
        Running running = Running.NONE.with(JobKind.CI_ASSESS);
        assertThat(running).isEqualTo(new Running(1, 0, 1));
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, running, true, DEFAULTS)).isTrue();
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, running.with(JobKind.AUTHOR), true, DEFAULTS))
                .isTrue();
        assertThat(DispatchRules.hasCapacity(
                        JobKind.AUTHOR, running.with(JobKind.AUTHOR).with(JobKind.AUTHOR), true, DEFAULTS))
                .isFalse();
    }

    @Test
    void aQueuedCiAssessKeepsTheLastSlotAwayFromAnAuthor() {
        Queued ciAssess = queued("JDK-8000004", JobKind.CI_ASSESS);
        Queued first = queued("JDK-8000002", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(2)));
        Queued second = queued("JDK-8000003", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(1)));
        Snapshot snapshot = production(List.of(running("JDK-8000001", JobKind.AUTHOR)), first, second, ciAssess);

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(first.job().jobId(), ciAssess.job().jobId());
    }

    @Test
    void aRunningReviewIsTheReservedSlotItself() {
        // One review runs: the other two slots are free for the other kinds.
        Running oneReview = new Running(1, 0, 1);
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, oneReview, true, DEFAULTS))
                .isTrue();
        Running reviewAndAuthor = oneReview.with(JobKind.AUTHOR);
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, reviewAndAuthor, true, DEFAULTS))
                .isTrue();
        Running reviewAndTwoAuthors = reviewAndAuthor.with(JobKind.AUTHOR);
        assertThat(DispatchRules.hasCapacity(JobKind.AUTHOR, reviewAndTwoAuthors, true, DEFAULTS))
                .isFalse();
    }

    @Test
    void nothingStartsAtTheCapEvenForReviewAndFix() {
        Running full = new Running(3, 0, 0);
        assertThat(DispatchRules.hasCapacity(JobKind.REVIEW, full, true, DEFAULTS)).isFalse();
        assertThat(DispatchRules.hasCapacity(JobKind.FIX, full, false, DEFAULTS)).isFalse();
    }

    @Test
    void runningCountsFollowTheKindThatStarts() {
        Running running = Running.NONE
                .with(JobKind.TRIAGE)
                .with(JobKind.REVIEW)
                .with(JobKind.FIX)
                .with(JobKind.AUTHOR)
                .with(JobKind.RELEASE);
        assertThat(running).isEqualTo(new Running(5, 1, 2));
    }

    @Test
    void securityAuthorsDoNotTakeTheSlotReservedForAPendingReview() {
        // One author runs. Two cpu-security authors outrank the review, but the last slot is kept for the review.
        Queued sec1 = queued("JDK-8000002", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(2)));
        Queued sec2 = queued("JDK-8000003", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(1)));
        Queued review = queued("JDK-8000004", JobKind.REVIEW);
        Snapshot snapshot = production(List.of(running("JDK-8000001", JobKind.AUTHOR)), sec1, sec2, review);

        assertThat(ids(DispatchRules.select(snapshot)))
                .containsExactly(sec1.job().jobId(), review.job().jobId());
    }

    @Test
    void withoutAReviewOrFixTheLastSlotGoesToAnAuthor() {
        Queued first = queued("JDK-8000002", JobKind.AUTHOR);
        Queued second = queued("JDK-8000003", JobKind.AUTHOR);
        Snapshot snapshot = production(List.of(running("JDK-8000001", JobKind.AUTHOR)), first, second);

        assertThat(DispatchRules.select(snapshot)).hasSize(2);
    }

    @Test
    void aRunningFixOccupiesTheReservedSlot() {
        // The reserved slot is one slot: a running fix is already using it, so the other two are free for any kind.
        Queued sec1 = queued("JDK-8000002", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(3)));
        Queued sec2 = queued("JDK-8000003", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(2)));
        Queued fix = queued("JDK-8000004", JobKind.FIX);
        Snapshot snapshot = production(List.of(running("JDK-8000001", JobKind.FIX)), sec1, sec2, fix);

        // total 1; sec1 -> 2; sec2 -> 3; the queued fix has to wait for the cap, as every kind does.
        assertThat(ids(DispatchRules.select(snapshot)))
                .containsExactly(sec1.job().jobId(), sec2.job().jobId());
    }

    // ---- rule 3: per-bug exclusivity

    @Test
    void bugIsFreeOnlyWhenNothingElseHoldsIt() {
        assertThat(DispatchRules.bugIsFree("JDK-8000001", Set.of("JDK-8000002"))).isTrue();
        assertThat(DispatchRules.bugIsFree("JDK-8000001", Set.of("JDK-8000001"))).isFalse();
    }

    @Test
    void aBugWithARunningJobStartsNothingElse() {
        Snapshot snapshot = production(
                List.of(running("JDK-8000001", JobKind.AUTHOR)),
                queued("JDK-8000001", JobKind.REVIEW),
                queued("JDK-8000002", JobKind.TRIAGE));

        assertThat(bugs(DispatchRules.select(snapshot))).containsExactly("JDK-8000002");
    }

    @Test
    void onlyTheBestQueuedJobOfABugIsSelected() {
        Queued review = queued("JDK-8000001", JobKind.REVIEW);
        Queued fix = queued("JDK-8000001", JobKind.FIX);
        Queued author = queued("JDK-8000001", JobKind.AUTHOR);
        Snapshot snapshot = production(List.of(), author, review, fix);

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(fix.job().jobId());
    }

    @Test
    void aJobThatIsNotSelectedForTheModeDoesNotHoldItsBug() {
        // Stage mode: the author of the bug is not eligible, so it must not hide the bug's triage job.
        Queued author = queued("JDK-8000001", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(9)));
        Queued triage = queued("JDK-8000001", JobKind.TRIAGE);
        Snapshot stage = snapshot(Mode.STAGE, DEFAULTS, 0, List.of(), List.of(author, triage));

        assertThat(ids(DispatchRules.select(stage))).containsExactly(triage.job().jobId());
    }

    @Test
    void aBugHeldBackByTheCapStillCountsOnlyOnce() {
        Limits limits = new Limits(1, 1, 15);
        Queued fix = queued("JDK-8000001", JobKind.FIX);
        Queued author = queued("JDK-8000001", JobKind.AUTHOR);
        Snapshot snapshot = snapshot(Mode.PRODUCTION, limits, 0, List.of(), List.of(author, fix));

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(fix.job().jobId());
    }

    // ---- rule 4: priority order

    @Test
    void theOrderIsSecurityThenFixCiAssessReviewReleaseTriageAuthor() {
        Instant old = NOW.minus(Duration.ofDays(30));
        Queued sec = queued("JDK-8000001", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(1)));
        Queued fix = queued("JDK-8000002", JobKind.FIX, false, NOW);
        Queued ciAssess = queued("JDK-8000006", JobKind.CI_ASSESS, false, NOW);
        Queued review = queued("JDK-8000003", JobKind.REVIEW, false, NOW);
        Queued release = queued("v11.0.30", JobKind.RELEASE, false, NOW);
        Queued triage = queued("JDK-8000004", JobKind.TRIAGE, false, NOW);
        Queued author = queued("JDK-8000005", JobKind.AUTHOR, false, old);

        List<Queued> sorted = new ArrayList<>(List.of(author, triage, release, review, ciAssess, fix, sec));
        sorted.sort(DispatchRules.PRIORITY);

        assertThat(ids(sorted))
                .containsExactly(
                        sec.job().jobId(),
                        fix.job().jobId(),
                        ciAssess.job().jobId(),
                        review.job().jobId(),
                        release.job().jobId(),
                        triage.job().jobId(),
                        author.job().jobId());
    }

    @Test
    void aSecurityTriageBeatsANormalFix() {
        Queued fix = queued("JDK-8000001", JobKind.FIX);
        Queued securityTriage = queued("JDK-8000002", JobKind.TRIAGE, true, NOW);

        List<Queued> sorted = new ArrayList<>(List.of(fix, securityTriage));
        sorted.sort(DispatchRules.PRIORITY);

        assertThat(ids(sorted)).containsExactly(securityTriage.job().jobId(), fix.job().jobId());
    }

    @Test
    void authorsRunOldestDiscoveryFirst() {
        Queued newest = queued("JDK-8000001", JobKind.AUTHOR, false, NOW.minus(Duration.ofDays(1)));
        Queued oldest = queued("JDK-8000002", JobKind.AUTHOR, false, NOW.minus(Duration.ofDays(5)));
        Queued middle = queued("JDK-8000003", JobKind.AUTHOR, false, NOW.minus(Duration.ofDays(3)));

        List<Queued> sorted = new ArrayList<>(List.of(newest, oldest, middle));
        sorted.sort(DispatchRules.PRIORITY);

        assertThat(ids(sorted))
                .containsExactly(oldest.job().jobId(), middle.job().jobId(), newest.job().jobId());
    }

    @Test
    void equalDiscoveryFallsBackToCreationTimeThenJobId() {
        Instant discovered = NOW.minus(Duration.ofDays(1));
        Queued first = queued("JDK-8000001", JobKind.AUTHOR, false, discovered);
        Queued second = queued("JDK-8000002", JobKind.AUTHOR, false, discovered);

        List<Queued> sorted = new ArrayList<>(List.of(second, first));
        sorted.sort(DispatchRules.PRIORITY);

        assertThat(ids(sorted)).containsExactly(first.job().jobId(), second.job().jobId());
    }

    @Test
    void selectStartsJobsInPriorityOrder() {
        Queued author = queued("JDK-8000001", JobKind.AUTHOR);
        Queued triage = queued("JDK-8000002", JobKind.TRIAGE);
        Queued review = queued("JDK-8000003", JobKind.REVIEW);
        Snapshot snapshot = production(List.of(), author, triage, review);

        assertThat(ids(DispatchRules.select(snapshot)))
                .containsExactly(review.job().jobId(), triage.job().jobId(), author.job().jobId());
    }

    @Test
    void whenTheCapCutsTheQueueTheLowestPrioritiesWait() {
        Queued fix = queued("JDK-8000001", JobKind.FIX);
        Queued review = queued("JDK-8000002", JobKind.REVIEW);
        Queued triage = queued("JDK-8000003", JobKind.TRIAGE);
        Queued author = queued("JDK-8000004", JobKind.AUTHOR);
        Limits limits = new Limits(2, 2, 15);
        Snapshot snapshot = snapshot(Mode.PRODUCTION, limits, 0, List.of(), List.of(author, triage, review, fix));

        assertThat(ids(DispatchRules.select(snapshot)))
                .containsExactly(fix.job().jobId(), review.job().jobId());
    }

    // ---- rule 5: backoff

    @Test
    void aJobIsDueWithoutNotBeforeOrOnceItHasPassed() {
        Job plain = job("JDK-8000001", JobKind.TRIAGE, JobState.QUEUED);
        assertThat(DispatchRules.isDue(plain, NOW)).isTrue();
        assertThat(DispatchRules.isDue(withNotBefore(plain, NOW.minusSeconds(1)), NOW)).isTrue();
        assertThat(DispatchRules.isDue(withNotBefore(plain, NOW), NOW)).isTrue();
        assertThat(DispatchRules.isDue(withNotBefore(plain, NOW.plusSeconds(1)), NOW))
                .isFalse();
    }

    @Test
    void onlyQueuedJobsAreDue() {
        for (JobState state : JobState.values()) {
            boolean due = DispatchRules.isDue(job("JDK-8000001", JobKind.TRIAGE, state), NOW);
            assertThat(due).as(state.name()).isEqualTo(state == JobState.QUEUED);
        }
    }

    @Test
    void aJobInBackoffIsSkippedAndTheNextOneStarts() {
        Queued waiting = new Queued(
                withNotBefore(job("JDK-8000001", JobKind.FIX, JobState.QUEUED), NOW.plus(Duration.ofMinutes(5))),
                false,
                NOW);
        Queued ready = queued("JDK-8000002", JobKind.AUTHOR);
        Snapshot snapshot = production(List.of(), waiting, ready);

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(ready.job().jobId());
    }

    @Test
    void aJobInBackoffDoesNotHoldItsBug() {
        Queued waiting = new Queued(
                withNotBefore(job("JDK-8000001", JobKind.FIX, JobState.QUEUED), NOW.plus(Duration.ofMinutes(5))),
                false,
                NOW);
        Queued ready = queued("JDK-8000001", JobKind.REVIEW);
        Snapshot snapshot = production(List.of(), waiting, ready);

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(ready.job().jobId());
    }

    // ---- rule 6: open-PR ceiling

    @Test
    void theCeilingHoldsOnlyAuthorJobs() {
        assertThat(DispatchRules.ceilingAllows(JobKind.AUTHOR, false, 14, 15)).isTrue();
        assertThat(DispatchRules.ceilingAllows(JobKind.AUTHOR, false, 15, 15)).isFalse();
        assertThat(DispatchRules.ceilingAllows(JobKind.AUTHOR, false, 40, 15)).isFalse();
        for (JobKind kind : List.of(JobKind.TRIAGE, JobKind.REVIEW, JobKind.FIX, JobKind.RELEASE)) {
            assertThat(DispatchRules.ceilingAllows(kind, false, 40, 15)).as(kind.name()).isTrue();
        }
    }

    @Test
    void securityAuthorsAreExemptFromTheCeiling() {
        assertThat(DispatchRules.ceilingAllows(JobKind.AUTHOR, true, 15, 15)).isTrue();
        assertThat(DispatchRules.ceilingAllows(JobKind.AUTHOR, true, 99, 15)).isTrue();
    }

    @Test
    void atTheCeilingAnAuthorWaitsButTheRestOfTheQueueRuns() {
        Queued author = queued("JDK-8000001", JobKind.AUTHOR);
        Queued triage = queued("JDK-8000002", JobKind.TRIAGE);
        Queued review = queued("JDK-8000003", JobKind.REVIEW);
        Queued fix = queued("JDK-8000004", JobKind.FIX);
        Snapshot snapshot =
                snapshot(Mode.PRODUCTION, DEFAULTS, 15, List.of(), List.of(author, triage, review, fix));

        assertThat(ids(DispatchRules.select(snapshot)))
                .containsExactly(fix.job().jobId(), review.job().jobId(), triage.job().jobId());
    }

    @Test
    void atTheCeilingASecurityAuthorStillStarts() {
        Queued security = queued("JDK-8000001", JobKind.AUTHOR, true, NOW.minus(Duration.ofDays(1)));
        Queued normal = queued("JDK-8000002", JobKind.AUTHOR);
        Snapshot snapshot = snapshot(Mode.PRODUCTION, DEFAULTS, 15, List.of(), List.of(normal, security));

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(security.job().jobId());
    }

    @Test
    void belowTheCeilingAuthorsStart() {
        Queued author = queued("JDK-8000001", JobKind.AUTHOR);
        Snapshot snapshot = snapshot(Mode.PRODUCTION, DEFAULTS, 14, List.of(), List.of(author));

        assertThat(ids(DispatchRules.select(snapshot))).containsExactly(author.job().jobId());
    }

    @Test
    void theCeilingDoesNotCountTheAuthorsThatStartNow() {
        // The ceiling compares open PRs: authors that start in this pass have none yet.
        Limits limits = new Limits(3, 2, 1);
        Queued first = queued("JDK-8000001", JobKind.AUTHOR);
        Queued second = queued("JDK-8000002", JobKind.AUTHOR);
        Snapshot snapshot = snapshot(Mode.PRODUCTION, limits, 0, List.of(), List.of(first, second));

        assertThat(DispatchRules.select(snapshot)).hasSize(2);
    }

    // ---- everything together

    @Test
    void anEmptyQueueSelectsNothing() {
        assertThat(DispatchRules.select(production(List.of()))).isEmpty();
    }

    @Test
    void aSnapshotCopiesItsLists() {
        List<Job> inFlight = new ArrayList<>();
        List<Queued> queue = new ArrayList<>();
        Snapshot snapshot = new Snapshot(Mode.PRODUCTION, false, NOW, DEFAULTS, 0, inFlight, queue);
        queue.add(queued("JDK-8000001", JobKind.TRIAGE));
        inFlight.add(running("JDK-8000002", JobKind.AUTHOR));

        assertThat(snapshot.queued()).isEmpty();
        assertThat(snapshot.inFlight()).isEmpty();
    }
}
