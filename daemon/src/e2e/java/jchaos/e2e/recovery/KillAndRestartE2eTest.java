package jchaos.e2e.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import jchaos.e2e.recovery.CrashingGateway.CrashPoint;
import jchaos.e2e.recovery.CrashingGateway.Phase;
import jchaos.github.IssueSnapshot;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.WorkflowRun;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.publish.Templates;
import jchaos.recovery.RecoveryWorld;
import jchaos.release.ReleaseRecord;
import jchaos.release.ReleaseState;
import jchaos.release.Schedule;
import jchaos.release.ScheduledRelease;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * The kill-and-restart test (architecture 3.4): the daemon is killed at a point of an end
 * to end run and started again over the same SQLite file, the same mirror and the same GitHub, and the run must end in
 * the state of the run that was never killed, with no object on GitHub twice.
 *
 * <p>The run is the production pipeline and a scheduled release in one: a queued backport is authored, opened as a PR,
 * reviewed (once with change requests, so the fix loop runs), gated on CI, squash-merged by the train, and later the
 * release due on its date is cut, verified and tagged. The agents and the CI are outside the daemon, as they are in
 * production: {@link #actors} completes the jobs the daemon queued and reports CI for every branch it pushed. They are
 * driven by the state alone, so the same loop resumes after any restart.
 *
 * <p>A kill is a {@link SimulatedCrash} at a call that writes to GitHub ({@link CrashingGateway}), before the call or after
 * it: the push that did not happen and the push that happened without the daemon learning of it, for the push of every
 * branch and tag, the creation of every issue and PR, comment, review, label and the merge. The kill points of the
 * systematic test are all the calls of the uninterrupted run that changed GitHub; the random test kills at several
 * points in a row, which includes kills in the recovery pass of an earlier restart.
 *
 * <p>The state that is compared is the one that is the outcome of the run: the candidate and its jobs, the release
 * record, and everything on GitHub (issues with labels and state, PRs, comments by dedupe key, reviews, branches, tags,
 * merges). Commit ids are replaced by names, because each run has its own repositories.
 */
class KillAndRestartE2eTest {

    private static final String BUG = "JDK-8000101";
    private static final Map<String, String> CONFIG = Map.of(
            "jchaos.release.schedule", "2026-12-09=11.0.34",
            "jchaos.ci.start-timeout", "15m",
            "jchaos.ci.timeout", "3h");
    private static final int MAX_CYCLES = 60;
    private static final long SEED = Long.getLong("jchaos.e2e.seed", 20261204L);
    private static final int RANDOM_RUNS = Integer.getInteger("jchaos.e2e.random-runs", 16);

    @TempDir
    Path tmp;

    private int runs;

    /** The commits the scripted agents deliver. */
    private record Seed(String upstream, String authored, String fixed) {}

    private record Outcome(String state, int crashes, int calls, List<Integer> effectiveCalls, Map<Integer, String> names) {}

    // ---- the tests

    @Test
    void anUninterruptedRunMergesTheBackportAndTagsTheRelease() {
        Outcome reference = run("reference", List.of(), true);
        assertThat(reference.state())
                .contains("candidate " + BUG + " status=merged")
                .contains("release jdk-11.0.34-ga state=tagged")
                .contains("tags [jdk-11.0.34-ga]")
                .contains("merged [")
                .doesNotContain("merged []");
        assertThat(reference.crashes()).isZero();
        assertThat(reference.effectiveCalls())
                .as("the run changes GitHub at enough points for the kill points to cover every step")
                .hasSizeGreaterThan(15);
    }

    @TestFactory
    Stream<DynamicTest> aKillBeforeOrAfterEveryCallThatChangesGitHubEndsInTheStateOfTheUninterruptedRun() {
        Outcome reference = run("reference", List.of(), true);
        return reference.effectiveCalls().stream().flatMap(call -> Stream.of(Phase.BEFORE, Phase.AFTER)
                .map(phase -> new CrashPoint(call, phase))
                .map(point -> DynamicTest.dynamicTest("kill " + point + " " + reference.names().get(point.call()), () -> {
                    Outcome killed = run("kill-" + point.call() + "-" + point.phase(), List.of(point), false);
                    assertThat(killed.crashes()).as("the kill point was reached").isEqualTo(1);
                    assertThat(killed.state()).isEqualTo(reference.state());
                })));
    }

    @Test
    void severalKillsInARowAtRandomPointsEndInTheStateOfTheUninterruptedRun() {
        Outcome reference = run("reference", List.of(), true);
        Random random = new Random(SEED);
        for (int i = 0; i < RANDOM_RUNS; i++) {
            List<CrashPoint> plan = new ArrayList<>();
            int kills = 1 + random.nextInt(3);
            for (int k = 0; k < kills; k++) {
                // calls are counted from the restart, and a restart makes fewer of them than the whole run
                int bound = k == 0 ? reference.calls() : Math.max(1, reference.calls() / 2);
                plan.add(new CrashPoint(1 + random.nextInt(bound), random.nextBoolean() ? Phase.BEFORE : Phase.AFTER));
            }
            String label = "seed " + SEED + " run " + i + " " + plan;
            Outcome killed;
            try {
                killed = run("random-" + i, plan, false);
            } catch (AssertionError | RuntimeException e) {
                throw new AssertionError(label + ": " + e.getMessage(), e);
            }
            assertThat(killed.crashes()).as(label).isGreaterThanOrEqualTo(1);
            assertThat(killed.state()).as(label).isEqualTo(reference.state());
        }
    }

    // ---- one run

    /**
     * Starts the daemon over a fresh world and drives it to the end, killing it at {@code plan}: each point is armed after
     * the restart that follows the previous one.
     */
    private Outcome run(String name, List<CrashPoint> plan, boolean trackEffects) {
        CrashingGateway gateway = new CrashingGateway(trackEffects);
        try (RecoveryWorld world = new RecoveryWorld(tmp.resolve(name + "-" + (runs++)), CONFIG, gateway)) {
            gateway.mergeCommitFactory = world::squashMergeOnOrigin;
            Seed seed = seed(world, gateway);
            Deque<CrashPoint> pending = new ArrayDeque<>(plan);
            if (!pending.isEmpty()) {
                gateway.arm(pending.pop());
            }
            int crashes = 0;
            boolean started = false;
            while (true) {
                try {
                    if (started) {
                        world.restart();
                    }
                    started = true;
                    world.pass.run(false, () -> {});
                    drive(world, seed);
                    break;
                } catch (SimulatedCrash kill) {
                    crashes++;
                    if (pending.isEmpty()) {
                        gateway.disarm();
                    } else {
                        gateway.arm(pending.pop());
                    }
                    assertThat(crashes).as("kills of the plan " + plan).isLessThanOrEqualTo(plan.size());
                }
            }
            assertNoObjectTwice(gateway);
            return new Outcome(
                    snapshot(world, gateway, seed),
                    crashes,
                    gateway.totalCalls(),
                    gateway.effectiveCalls(),
                    gateway.effectiveCalls().stream()
                            .collect(java.util.stream.Collectors.toMap(call -> call, gateway::describe)));
        }
    }

    /** What exists before the daemon runs: the commits of the upstream, the accepted candidate and its issue. */
    private Seed seed(RecoveryWorld world, CrashingGateway gateway) {
        String upstream = world.commitUpstream("8000101: Backport me");
        String authored = world.commitUpstream("8000101: Backport of the fix");
        String fixed = world.commitUpstream("8000101: Backport of the fix, reviewed");
        int issue = gateway.ensureIssue(
                        OpContext.bug(BUG),
                        new Markers.BackportMarker(BUG, upstream),
                        "Backport " + BUG,
                        "body",
                        Set.of(Labels.BACKPORT, CandidateStatus.QUEUED.label()))
                .value()
                .number();
        world.store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(BUG, "Backport me", upstream));
            w.updateCandidate(BUG, Optional.empty(), CandidatePatch.create()
                    .setStatus(CandidateStatus.QUEUED)
                    .setTriage(TriageVerdict.ACCEPT, "Accepted")
                    .setIssueNumber(issue));
        });
        gateway.followIntentProtocol(() -> world.store, world.baseSha);
        gateway.startCounting();
        return new Seed(upstream, authored, fixed);
    }

    /** The loop of the daemon with the outside world around it, until the release is tagged and reported. */
    private void drive(RecoveryWorld world, Seed seed) {
        for (int cycle = 0; cycle < MAX_CYCLES; cycle++) {
            actors(world, seed);
            world.watcher.tick();
            if (finished(world)) {
                for (int settle = 0; settle < 2; settle++) {
                    actors(world, seed);
                    world.watcher.tick();
                }
                return;
            }
        }
        fail("the run did not finish in %d cycles: %s", MAX_CYCLES, describe(world));
    }

    private boolean finished(RecoveryWorld world) {
        String tag = release(world).tag();
        Optional<ReleaseRecord> record = world.releases.readReleaseRecord(tag);
        return world.store.candidate(BUG).map(c -> c.status() == CandidateStatus.MERGED).orElse(false)
                && record.map(r -> r.state() == ReleaseState.TAGGED).orElse(false)
                && world.gateway.findIssueByTitle(Templates.releaseReportTitle(tag)).isPresent();
    }

    private String describe(RecoveryWorld world) {
        Candidate candidate = world.store.candidate(BUG).orElseThrow();
        String tag = release(world).tag();
        return "candidate " + candidate.status() + " pr=" + candidate.prNumber() + ", jobs "
                + world.store.jobsOf(BUG).stream().map(j -> j.kind() + ":" + j.state()).toList() + ", release "
                + world.releases.readReleaseRecord(tag) + ", branches " + new TreeMap<>(world.gateway.remoteBranchesMap)
                + ", tags " + new TreeMap<>(world.gateway.remoteTagsMap);
    }

    private ScheduledRelease release(RecoveryWorld world) {
        return Schedule.of(
                        world.config.release().schedule(),
                        world.config.repo().tagPrefix().orElse(""),
                        world.config.scan().since())
                .entries()
                .get(0);
    }

    // ---- the world around the daemon

    /** The agents, the CI and the calendar: they act on what the daemon left in the store and on GitHub. */
    private void actors(RecoveryWorld world, Seed seed) {
        for (Job job : world.store.jobsByState(Set.of(JobState.QUEUED, JobState.RUNNING))) {
            complete(world, job, resultOf(world, seed, job));
        }
        for (Map.Entry<String, String> branch : new TreeMap<>(world.gateway.remoteBranchesMap).entrySet()) {
            String sha = branch.getValue();
            if (!branch.getKey().equals("master") && !world.gateway.workflowRunsMap.containsKey(sha)) {
                world.gateway.workflowRunsMap.put(sha, List.of(new WorkflowRun(
                        9000 + world.gateway.workflowRunsMap.size(),
                        "CI",
                        sha,
                        branch.getKey(),
                        "completed",
                        Optional.of("success"),
                        world.clock.instant())));
            }
        }
        boolean merged = world.store.candidate(BUG).map(c -> c.status() == CandidateStatus.MERGED).orElse(false);
        LocalDate date = release(world).date();
        if (merged && world.clock.instant().isBefore(date.atTime(6, 0).toInstant(ZoneOffset.UTC))) {
            world.clock.set(date.atTime(6, 0).toInstant(ZoneOffset.UTC));
        }
    }

    /** The result.json of the job that the agent writes, or {@code null} for the job that has none (the release script). */
    private String resultOf(RecoveryWorld world, Seed seed, Job job) {
        return switch (job.kind()) {
            case AUTHOR -> ready("author", seed.authored());
            case FIX -> ready("fix", seed.fixed());
            case REVIEW -> world.store.countJobs(BUG, JobKind.FIX) == 0
                    ? """
                            {"schema":"jchaos.result.v1","kind":"review","bug_id":"%s","outcome":"REQUEST_CHANGES","head_sha":"%s",
                             "summary":"Fix needed","findings":[{"severity":"major","file":"src/Main.java","note":"error"}]}"""
                            .formatted(BUG, seed.authored())
                    : """
                            {"schema":"jchaos.result.v1","kind":"review","bug_id":"%s","outcome":"APPROVE","head_sha":"%s",
                             "summary":"Approved","findings":[],"tests":{"status":"pass"}}"""
                            .formatted(BUG, seed.fixed());
            case RELEASE -> null;
            case TRIAGE -> throw new IllegalStateException("the candidate is triaged already");
            case CI_ASSESS -> throw new IllegalStateException("the scenario has no failed CI run to assess");
        };
    }

    private static String ready(String kind, String head) {
        return """
                {"schema":"jchaos.result.v1","kind":"%s","bug_id":"%s","outcome":"READY","head_sha":"%s",
                 "summary":"Done","build":{"status":"pass"}}""".formatted(kind, BUG, head);
    }

    private void complete(RecoveryWorld world, Job job, String resultJson) {
        world.store.run(Durability.NORMAL, w -> {
            if (job.state() == JobState.QUEUED) {
                w.transitionJob(job.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING).setStartedAt(world.clock.instant()));
            }
            JobPatch end = JobPatch.to(JobState.SUCCEEDED).setFinishedAt(world.clock.instant());
            if (resultJson != null) {
                end.setResultJson(resultJson);
            }
            w.transitionJob(job.jobId(), JobState.RUNNING, end);
        });
    }

    // ---- what is compared

    private String snapshot(RecoveryWorld world, CrashingGateway gateway, Seed seed) {
        Map<String, String> names = new HashMap<>();
        names.put(world.baseSha, "<base>");
        names.put(seed.upstream(), "<upstream>");
        names.put(seed.authored(), "<authored>");
        names.put(seed.fixed(), "<fixed>");
        StringBuilder out = new StringBuilder();

        Candidate c = world.store.candidate(BUG).orElseThrow();
        c.mergeCommit().ifPresent(merge -> names.put(merge, "<merge>"));
        out.append("candidate %s status=%s issue=%s branch=%s pr=%s retriggers=%d failure=%s merged=%s%n".formatted(
                c.bugId(), c.status().wire(), c.issueNumber(), c.branch(), c.prNumber(), c.ciRetriggers(),
                c.failureReason(), c.mergeCommit()));
        String tag = release(world).tag();
        for (String owner : List.of(BUG, tag)) {
            for (JobKind kind : JobKind.values()) {
                int count = world.store.countJobs(owner, kind);
                if (count > 0) {
                    out.append("jobs %s %s x%d latest=%s%n".formatted(
                            owner, kind.wire(), count,
                            world.store.latestJob(owner, kind).map(Job::state).orElseThrow()));
                }
            }
        }
        ReleaseRecord record = world.releases.readReleaseRecord(tag).orElseThrow();
        out.append("release %s state=%s branch=%s base=%s tag=%s reason=%s%n".formatted(
                tag, record.state().name().toLowerCase(), record.releaseBranch(), record.baseSha(), record.tag(),
                record.reason()));

        for (IssueSnapshot issue : new TreeMap<>(gateway.issues()).values()) {
            out.append("issue #%d '%s' open=%s labels=%s%n".formatted(
                    issue.number(), issue.title(), issue.open(), new TreeSet<>(issue.labels())));
        }
        for (PullSnapshot pull : new TreeMap<>(gateway.pulls()).values()) {
            out.append("pull #%d head=%s@%s open=%s merged=%s labels=%s%n".formatted(
                    pull.number(), pull.headRef(), pull.headSha(), pull.open(), pull.merged(), new TreeSet<>(pull.labels())));
            out.append("reviews #%d %s%n".formatted(
                    pull.number(),
                    gateway.reviews(pull.number()).stream()
                            .map(r -> normalize(r.commitSha(), names))
                            .sorted()
                            .toList()));
        }
        new TreeMap<>(gateway.comments()).forEach((number, comments) -> out.append("comments #%d %s%n".formatted(
                number, comments.stream().map(r -> r.dedupeKey()).sorted().toList())));
        out.append("branches ").append(new TreeMap<>(gateway.remoteBranchesMap)).append('\n');
        out.append("tags ").append(new TreeSet<>(gateway.remoteTagsMap.keySet())).append('\n');
        out.append("merged ").append(gateway.mergedPulls).append('\n');
        out.append("closed ").append(new TreeSet<>(gateway.closedPulls)).append('\n');
        out.append("deleted ").append(new TreeSet<>(gateway.deletedBranches)).append('\n');
        return normalize(out.toString(), names);
    }

    /** The commit ids of a run are its own: they become names, and the short form in a release branch name too. */
    private static String normalize(String text, Map<String, String> names) {
        String result = text;
        for (Map.Entry<String, String> name : names.entrySet()) {
            result = result.replace(name.getKey(), name.getValue()).replace(name.getKey().substring(0, 12), name.getValue());
        }
        return result;
    }

    /** No branch, PR, comment, review, tag or release report exists twice, whatever the daemon repeated after a restart. */
    private void assertNoObjectTwice(CrashingGateway gateway) {
        List<IssueSnapshot> issues = new ArrayList<>(gateway.issues().values());
        assertThat(issues.stream().map(IssueSnapshot::title).toList()).as("issue titles").doesNotHaveDuplicates();
        assertThat(issues.stream().flatMap(i -> i.marker().stream()).map(Markers::render).toList())
                .as("issue markers")
                .doesNotHaveDuplicates();
        List<PullSnapshot> pulls = new ArrayList<>(gateway.pulls().values());
        assertThat(pulls.stream().map(PullSnapshot::headRef).toList()).as("PR heads").doesNotHaveDuplicates();
        assertThat(pulls.stream().flatMap(p -> p.marker().stream()).map(Markers::render).toList())
                .as("PR markers")
                .doesNotHaveDuplicates();
        gateway.comments().forEach((number, comments) -> assertThat(
                        comments.stream().map(comment -> comment.dedupeKey()).toList())
                .as("comments of #" + number)
                .doesNotHaveDuplicates());
        for (PullSnapshot pull : pulls) {
            assertThat(gateway.reviews(pull.number()).stream().map(r -> r.commitSha()).toList())
                    .as("reviews of #" + pull.number())
                    .doesNotHaveDuplicates();
        }
        assertThat(gateway.mergedPulls).as("merged PRs").doesNotHaveDuplicates();
        assertThat(gateway.remoteTagsMap.keySet()).as("tags").containsExactly("jdk-11.0.34-ga");
        assertThat(gateway.issues().values().stream()
                        .filter(i -> i.title().equals(Templates.releaseReportTitle("jdk-11.0.34-ga")))
                        .count())
                .as("release reports")
                .isEqualTo(1);
        assertThat(gateway.remoteBranchesMap.keySet().stream().filter(b -> b.startsWith("release/")).count())
                .as("release branches")
                .isEqualTo(1);
    }
}
