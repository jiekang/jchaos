package jchaos.prod;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import jchaos.config.JchaosConfig;
import jchaos.config.Secrets;
import jchaos.dispatch.Dispatcher;
import jchaos.dispatch.ProductionLaunchPlanner;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.fakes.TestConfig;
import jchaos.gate.CiTracker;
import jchaos.gate.MergeGate;
import jchaos.gate.train.MergeTrain;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.github.Created;
import jchaos.github.Labels;
import jchaos.github.MergeResult;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.ops.DailyReportGenerator;
import jchaos.pr.Janitor;
import jchaos.pr.ResultProcessor;
import jchaos.publish.Templates;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.SqliteStateStore;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.FakePodman;
import jchaos.watch.CiEvidenceCollector;
import jchaos.watch.CiEvidenceService;
import jchaos.watch.CiEvidenceStore;
import jchaos.watch.LedgerWatcher;
import jchaos.watch.prereq.PrerequisiteService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CA.8, the integration scenarios of the CI assessment and the CI waiver, on a fixed (mutable) clock.
 *
 * <p>The real {@link LedgerWatcher}, {@link ResultProcessor}, {@link MergeGate}, {@link MergeTrain},
 * {@link ProductionLaunchPlanner}, {@link Dispatcher}, {@link ContainerSupervisor}, the state store, the mirror and
 * the private CI evidence run together. GitHub is the in-memory {@link RecordingGitHubGateway} (as in
 * {@link ProductionPipelineTest}; the HTTP side of the evidence collection is tested against WireMock by the CA.2 tests).
 * Podman is the fake: its scripted container runs the <b>real stub {@code bob}</b> ({@code docker/stub/bob}) on the
 * job directory that the supervisor wrote, so the result of a {@code ci-assess} job is what the stub returns for the
 * evidence of the job, and a {@code fix} job is a scripted commit with a bundle. The same scenarios against a real
 * container are in {@code jchaos.e2e.prod.CiAssessE2eTest} ({@code -Pe2e}).
 *
 * <p>Names carry the acceptance criterion of {@code docs/test-review.implementation.md} section 3 ({@code c1} to
 * {@code c9}) and the scenario letter of CA.8 ({@code a} to {@code k}).
 */
class CiAssessPipelineTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");
    private static final Path STUB = Path.of("..", "docker", "stub", "bob").toAbsolutePath().normalize();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROMPT = "Activate jchaos-job-contract. Read /workspace/job/job.json.\n";
    private static final List<String> ARGS = List.of(
            "run", "--mode", "agent", "--trust", "--accept-license", "--format", "stream-json", "--max-turns", "5",
            "--max-cost", "1.5");
    private static final String BOB_KEY = "pipeline-bob-key-not-a-secret-1234";
    private static final String GITHUB_KEY = "pipeline-github-key-not-a-secret-5678";

    private static final String LINUX = "test-linux-x64";
    private static final String WINDOWS = "test-windows-x64";
    private static final String BUILD = "build-linux-x64";

    /** The stub scenarios by bug id (docker/stub/bob). */
    private static final String UNRELATED = "JDK-9000015";
    private static final String RELATED = "JDK-9000016";
    private static final String INCONCLUSIVE = "JDK-9000017";
    private static final String INVENTED = "JDK-9000018";
    private static final String UNRELATED_MEDIUM = "JDK-9000020";

    @TempDir
    Path tmp;

    private Path home;
    private Path upstreamSource;
    private Path upstream;
    private Path origin;
    private String baseSha;

    private MutableClock clock;
    private TestGateway gateway;
    private Map<String, String> overrides = new HashMap<>();
    private JchaosConfig config;
    private SqliteStateStore store;
    private GitMirrorManager mirror;
    private IntakeRepository intake;
    private CiEvidenceStore evidence;
    private MergeGate mergeGate;
    private ResultProcessor resultProcessor;
    private LedgerWatcher watcher;
    private ContainerSupervisor supervisor;
    private Dispatcher dispatcher;
    private FakePodman podman;

    /** What the scripted agent saw when its container started. */
    private final List<Launched> launched = new ArrayList<>();

    /** Runs inside the container of a {@code ci-assess} job, before the stub, for the head that moves meanwhile. */
    private Runnable whileAssessing = () -> {};

    /** Skips the processing of results in the watch cycle: a job that finishes right after that step. */
    private boolean holdResults;

    private int seq;
    private long nextRun = 5000;

    private record Launched(String kind, String bug, Path jobDir, List<String> files, Map<String, String> contents,
            jchaos.podman.ContainerSpec spec) {}

    private record Pr(String bug, int number, String branch, String head) {}

    /** The gateway of the tests: it can refuse merges, and fail the comment once (a daemon that dies in the middle). */
    private static final class TestGateway extends RecordingGitHubGateway {
        boolean holdMerges;
        boolean failNextComment;

        @Override
        public MergeResult mergePull(
                OpContext ctx, int number, String expectedHeadSha, String commitTitle, String commitMessage) {
            if (holdMerges) {
                return new MergeResult(MergeResult.Status.NOT_MERGEABLE, Optional.empty());
            }
            return super.mergePull(ctx, number, expectedHeadSha, commitTitle, commitMessage);
        }

        @Override
        public Created<Long> ensureComment(OpContext ctx, int number, String dedupeKey, String body) {
            if (failNextComment) {
                failNextComment = false;
                throw new IllegalStateException("the daemon is killed before it posts the comment");
            }
            return super.ensureComment(ctx, number, dedupeKey, body);
        }
    }

    // ---- set up

    @BeforeEach
    void setUp() throws Exception {
        GitFixture.assumeGit();
        assumeTrue(new ProcessBuilder("python3", "--version").start().waitFor() == 0, "python3 is needed");
        clock = new MutableClock(T0);
        home = Files.createDirectories(tmp.resolve("home"));
        upstreamSource = Files.createDirectories(tmp.resolve("upstream-src"));
        upstream = tmp.resolve("upstream.git");
        origin = tmp.resolve("origin.git");
        GitFixture.git(upstreamSource, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(upstreamSource, "src/Main.java", "public class Main {}\n");
        GitFixture.git(upstreamSource, "add", "-A");
        baseSha = commit("8000000: initial base");
        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), upstream.toString());
        GitFixture.git(tmp, "clone", "--quiet", "--bare", upstreamSource.toString(), origin.toString());
        gateway = new TestGateway();
        gateway.remoteBranchesMap.put("master", baseSha);
        podman = new FakePodman(clock);
        podman.script = this::agent;
        assemble();
    }

    @AfterEach
    void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    /** (Re)builds every component over the same home, mirror and fake GitHub: a daemon start. */
    private void assemble() {
        if (store != null) {
            store.close();
        }
        Map<String, String> props = new HashMap<>(Map.of(
                "jchaos.mode", "production",
                "jchaos.repo.slug", "jiekang/jchaos",
                "jchaos.repo.base-branch", "master",
                "jchaos.limits.max-fix-attempts", "3",
                "jchaos.limits.max-ci-retriggers", "2",
                "jchaos.limits.max-prerequisite-depth", "5",
                "jchaos.ci.start-timeout", "15m",
                "jchaos.ci.timeout", "3h"));
        props.putAll(overrides);
        config = TestConfig.of(home, props);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        DefaultProcessRunner runner = new DefaultProcessRunner(clock);
        MirrorLock lock = new MirrorLock();
        mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(upstream.toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                runner,
                lock,
                clock);
        mirror.ensureMirror();
        mirror.fetchOrigin();
        mirror.fetchUpstream();
        intake = new IntakeRepository(runner, home, lock);
        evidence = new CiEvidenceStore(config);
        PrerequisiteService prereq = new PrerequisiteService(mirror, config);
        mergeGate = new MergeGate(store, mirror, config, evidence, gateway);
        resultProcessor = new ResultProcessor(store, gateway, mirror, intake, prereq, config, clock, mergeGate) {
            @Override
            public void processCompletedJobs() {
                if (!holdResults) {
                    super.processCompletedJobs();
                }
            }
        };
        MergeTrain train = new MergeTrain(store, gateway, mirror, mergeGate, prereq, resultProcessor, config, clock);
        Janitor janitor = new Janitor(store, gateway, config, clock, resultProcessor);
        watcher = new LedgerWatcher(
                store,
                gateway,
                config,
                clock,
                prereq,
                new CiTracker(store, gateway, config, clock),
                resultProcessor,
                train,
                janitor,
                mirror,
                null,
                null,
                new CiEvidenceService(store, config, new CiEvidenceCollector(gateway, config), evidence),
                mergeGate);
        Secrets secrets = new Secrets() {
            @Override
            public String githubApiKey() {
                return GITHUB_KEY;
            }

            @Override
            public String bobApiKey() {
                return BOB_KEY;
            }
        };
        supervisor = new ContainerSupervisor(store, mirror, podman, intake, config, secrets, clock);
        dispatcher = new Dispatcher(
                store,
                config,
                clock,
                supervisor,
                null,
                new ProductionLaunchPlanner(config, store, gateway, mirror, resultProcessor, evidence));
    }

    private void reconfigure(Map<String, String> more) {
        overrides.putAll(more);
        assemble();
    }

    // ---- the scripted agent: the real stub bob for ci-assess, a commit and a bundle for fix

    private FakePodman.Exit agent(jchaos.podman.ContainerSpec spec, Path workspace, Path jobDir)
            throws Exception {
        JsonNode job = JSON.readTree(Files.readString(jobDir.resolve("job.json")));
        String kind = job.path("kind").asText();
        List<String> files;
        Map<String, String> contents = new HashMap<>();
        try (Stream<Path> listing = Files.list(jobDir)) {
            files = listing.map(p -> p.getFileName().toString()).sorted().toList();
        }
        for (String name : files) {
            if (name.endsWith(".md") || name.endsWith(".log")) {
                contents.put(name, Files.readString(jobDir.resolve(name)));
            }
        }
        launched.add(new Launched(kind, job.path("bug_id").asText(), jobDir, files, contents, spec));
        if ("ci-assess".equals(kind)) {
            whileAssessing.run();
            return runStub(workspace, jobDir);
        }
        if ("fix".equals(kind)) {
            String bug = job.path("bug_id").asText();
            String base = git(workspace, "rev-parse", "HEAD").strip();
            GitFixture.write(workspace, "src/fix-" + bug + "-" + (++seq) + ".txt", "fix " + seq + "\n");
            Map<String, String> identity = Map.of(
                    "GIT_AUTHOR_NAME", "jchaos", "GIT_AUTHOR_EMAIL", "jchaos@users.noreply.github.com",
                    "GIT_COMMITTER_NAME", "jchaos", "GIT_COMMITTER_EMAIL", "jchaos@users.noreply.github.com");
            GitFixture.run(workspace, identity, "add", "-A");
            GitFixture.run(workspace, identity, "commit", "--quiet", "-m", bug.substring(4) + ": stub fix " + seq);
            String head = git(workspace, "rev-parse", "HEAD").strip();
            git(workspace, "bundle", "create", "--quiet", jobDir.resolve("result.bundle").toString(), base + "..HEAD");
            Files.writeString(jobDir.resolve("result.json"), """
                    {"schema":"jchaos.result.v1","kind":"fix","bug_id":"%s","outcome":"READY","head_sha":"%s",
                     "summary":"Fixed.","adaptations":[],"build":{"status":"pass"},
                     "tests":{"status":"pass","targets":["a.java"]}}""".formatted(bug, head));
            return FakePodman.Exit.exited(0);
        }
        throw new IllegalStateException("the scripted agent does not run " + kind);
    }

    private FakePodman.Exit runStub(Path workspace, Path jobDir) throws Exception {
        List<String> command = new ArrayList<>(List.of("python3", STUB.toString()));
        command.addAll(ARGS);
        ProcessBuilder builder = new ProcessBuilder(command).directory(workspace.toFile());
        builder.environment().put("JOB_DIR", jobDir.toString());
        builder.environment().put("JDK_DIR", workspace.toString());
        builder.environment().put("HOME", tmp.toString());
        builder.environment().remove("STUB_SCENARIO");
        Process process = builder.start();
        process.getOutputStream().write(PROMPT.getBytes(StandardCharsets.UTF_8));
        process.getOutputStream().close();
        process.getInputStream().readAllBytes();
        String err = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as("stub bob: " + err).isZero();
        return FakePodman.Exit.exited(0);
    }

    // ---- the pipeline, step by step

    private String commit(String message) {
        GitFixture.run(upstreamSource, Map.of(), "commit", "--allow-empty", "--quiet", "-m", message);
        String sha = GitFixture.git(upstreamSource, "rev-parse", "HEAD").strip();
        if (Files.exists(upstream)) {
            GitFixture.git(upstreamSource, "push", "--quiet", upstream.toString(), "master");
        }
        return sha;
    }

    /** One watch cycle, a minute after the last step. */
    private void cycle() {
        clock.advance(Duration.ofMinutes(1));
        watcher.tick();
    }

    /** One dispatcher and supervisor pass: launches the queued jobs (the scripted agent runs) and reaps them. */
    private void runJobs() {
        clock.advance(Duration.ofMinutes(1));
        dispatcher.dispatch();
        clock.advance(Duration.ofMinutes(1));
        supervisor.tick();
    }

    private void finish(Job job, String resultJson) {
        store.run(Durability.NORMAL, w -> {
            w.transitionJob(job.jobId(), JobState.QUEUED, JobPatch.to(JobState.RUNNING));
            w.transitionJob(job.jobId(), JobState.RUNNING,
                    JobPatch.to(JobState.SUCCEEDED).setResultJson(resultJson).setFinishedAt(clock.instant()));
        });
    }

    /** A candidate whose PR is open and approved at its head: author and review done, no CI run yet. */
    private Pr openApprovedPr(String bug) {
        String digits = bug.substring(4);
        String upstreamSha = commit(digits + ": upstream fix");
        mirror.fetchUpstream();
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bug, "Fix " + digits, upstreamSha));
            w.updateCandidate(bug, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });
        cycle();
        Job author = store.activeJob(bug, JobKind.AUTHOR).orElseThrow();
        String head = commit(digits + ": backport");
        mirror.fetchUpstream();
        finish(author, """
                {"schema":"jchaos.result.v1","kind":"author","bug_id":"%s","outcome":"READY","head_sha":"%s",
                 "summary":"Ready","build":{"status":"pass"}}""".formatted(bug, head));
        cycle();
        Candidate candidate = store.candidate(bug).orElseThrow();
        assertThat(candidate.status()).isEqualTo(CandidateStatus.REVIEWING);
        Pr pr = new Pr(bug, candidate.prNumber().getAsInt(), candidate.branch().orElseThrow(), head);
        approve(pr, head);
        return pr;
    }

    private void approve(Pr pr, String head) {
        Job review = store.activeJob(pr.bug(), JobKind.REVIEW).orElseThrow();
        finish(review, """
                {"schema":"jchaos.result.v1","kind":"review","bug_id":"%s","outcome":"APPROVE","head_sha":"%s",
                 "summary":"Approved","findings":[],"tests":{"status":"pass"}}""".formatted(pr.bug(), head));
    }

    /** The CI run of a head: a run with the given jobs, and for each failed job a log whose first line is the evidence. */
    private long ciRun(String head, String branch, String conclusion, String... failedJobs) {
        long run = ++nextRun;
        List<WorkflowJob> jobs = new ArrayList<>(List.of(new WorkflowJob(run * 10, "check", "completed", Optional.of("success"))));
        long id = run * 10;
        for (String name : failedJobs) {
            jobs.add(new WorkflowJob(++id, name, "completed", Optional.of("failure")));
            gateway.jobLogsMap.put(id, "java.net.SocketTimeoutException: Read timed out in " + name + "\n  at java.base/Socket.read\n");
        }
        gateway.workflowRunsMap.put(head, List.of(
                new WorkflowRun(run, "CI", head, branch, "completed", Optional.of(conclusion), clock.instant())));
        gateway.workflowJobsMap.put(run, jobs);
        return run;
    }

    private Pr failTests(Pr pr, String... failedJobs) {
        ciRun(pr.head(), pr.branch(), "failure", failedJobs);
        return pr;
    }

    /** The PR snapshot follows the head that the daemon pushed (the recording gateway does not do it itself). */
    private void syncPull(Pr pr, String head) {
        PullSnapshot current = gateway.pull(pr.number()).orElseThrow();
        gateway.seedPull(new PullSnapshot(
                current.number(), current.title(), current.body(), current.headRef(), head, current.baseRef(),
                current.open(), current.merged(), current.mergeCommitSha(), current.labels(), clock.instant()));
    }

    /** The head that the fix job pushed to the PR branch. */
    private String remoteHead(Pr pr) {
        return gateway.remoteBranch(pr.branch()).orElseThrow();
    }

    // ---- queries

    private List<Job> assessJobs(String bug) {
        return store.jobsOf(bug).stream().filter(j -> j.kind() == JobKind.CI_ASSESS).toList();
    }

    private List<Job> fixJobs(String bug) {
        return store.jobsOf(bug).stream().filter(j -> j.kind() == JobKind.FIX).toList();
    }

    private List<Event> events(String bug, String type) {
        return store.eventsOf(bug, 1000).stream().filter(e -> type.equals(e.type())).toList();
    }

    private static JsonNode readJson(Path file) {
        try {
            return JSON.readTree(Files.readString(file));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String detail(Event event, String field) {
        try {
            return JSON.readTree(event.detailJson().orElse("{}")).path(field).asText("");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private Optional<CiRun> run(Pr pr, String head) {
        return store.ciRun(pr.number(), head);
    }

    private long comments(Pr pr, String keyPrefix) {
        return gateway.comments().getOrDefault(pr.number(), List.of()).stream()
                .filter(c -> c.dedupeKey().startsWith(keyPrefix))
                .count();
    }

    private Set<String> labels(Pr pr) {
        return gateway.pull(pr.number()).orElseThrow().labels();
    }

    private Templates.CiAssessmentReport report() {
        return new DailyReportGenerator(store, gateway, config, clock)
                .computeReportData(LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC))
                .ciAssessment();
    }

    private CandidateStatus status(String bug) {
        return store.candidate(bug).orElseThrow().status();
    }

    // ---- shared scenario: an assessment that grants no waiver, the fix receives it, then green and merge

    /**
     * (b), (c), (d): the assessment is recorded and the waiver is refused with {@code condition}, T8 queues the fix,
     * the fix job gets {@code ci-assessment.md}, the new head is approved and green, and the PR merges with no waiver.
     */
    private void noWaiverFixGreenMerge(String bug, String outcome, String condition) {
        Pr pr = failTests(openApprovedPr(bug), LINUX, WINDOWS);
        cycle();
        assertThat(assessJobs(bug)).hasSize(1);
        assertThat(fixJobs(bug)).as("T8 is suppressed while the assessment is active").isEmpty();

        runJobs();

        Job assess = assessJobs(bug).getFirst();
        assertThat(assess.state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(events(bug, EventTypes.CI_ASSESSED)).hasSize(1);
        assertThat(detail(events(bug, EventTypes.CI_ASSESSED).getFirst(), "outcome")).isEqualTo(outcome);

        cycle();

        // no waiver; the refusal names the condition; the PR follows T8 with the assessment as feedback
        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isEmpty();
        assertThat(events(bug, EventTypes.CI_WAIVER_GRANTED)).isEmpty();
        assertThat(events(bug, EventTypes.CI_WAIVER_REFUSED)).hasSize(1);
        assertThat(detail(events(bug, EventTypes.CI_WAIVER_REFUSED).getFirst(), "condition")).isEqualTo(condition);
        assertThat(comments(pr, "ci-waiver:")).isZero();
        assertThat(labels(pr)).doesNotContain(Labels.CI_SAFE_TO_MERGE);
        assertThat(gateway.mergedPulls).isEmpty();
        assertThat(report().refusals()).containsExactly(new Templates.WaiverRefusal(pr.number(), condition));
        assertThat(report().waiversGranted()).isZero();
        assertThat(fixJobs(bug)).hasSize(1);
        assertThat(status(bug)).isEqualTo(CandidateStatus.FIXING);

        runJobs();

        Launched fix = launched.stream().filter(l -> l.kind().equals("fix")).findFirst().orElseThrow();
        assertThat(fix.files()).contains("ci-assessment.md", "ci-failure.log", "job.json");
        assertThat(fix.contents().get("ci-assessment.md"))
                .startsWith("## Automated CI Assessment: " + outcome)
                .contains(LINUX);
        assertThat(readJson(fix.jobDir().resolve("job.json")).path("feedback").toString())
                .contains("\"source\":\"ci-assessment\"")
                .contains("ci-assessment.md");
        assertThat(fixJobs(bug).getFirst().state()).isEqualTo(JobState.SUCCEEDED);

        cycle(); // the fix result is processed: the head is pushed, the review of the new head is queued
        String newHead = remoteHead(pr);
        assertThat(newHead).isNotEqualTo(pr.head());
        syncPull(pr, newHead);
        approve(pr, newHead);
        ciRun(newHead, pr.branch(), "success");

        cycle();

        assertThat(status(bug)).isEqualTo(CandidateStatus.MERGED);
        assertThat(gateway.mergedPulls).containsExactly(String.valueOf(pr.number()));
        assertThat(run(pr, newHead).orElseThrow().waiverJobId()).as("a green run needs and has no waiver").isEmpty();
        assertThat(assessJobs(bug)).as("a green run is not assessed").hasSize(1);
        assertThat(fixJobs(bug)).as("the fix ceiling is unchanged by the assessment").hasSize(1);
    }

    // ================================================================ (a) UNRELATED, HIGH: waiver and merge

    @Test
    void c1c2c9a_aFailedTestRunOfAnApprovedPrGetsOneAssessmentAndAWaiverAndTheSquashMerge() throws Exception {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX, WINDOWS);
        gateway.holdMerges = true;

        cycle();

        // criterion 1: exactly one ci-assess job per (pr, head, run), and T8 does not start a fix while it is active
        Job assess = assessJobs(UNRELATED).getFirst();
        long runId = run(pr, pr.head()).orElseThrow().runId().getAsLong();
        assertThat(assess.state()).isEqualTo(JobState.QUEUED);
        assertThat(assess.triggerFingerprint()).isEqualTo(pr.number() + ":" + pr.head() + ":" + runId);
        cycle();
        cycle();
        assertThat(assessJobs(UNRELATED)).hasSize(1);
        assertThat(fixJobs(UNRELATED)).isEmpty();

        runJobs();

        assertThat(store.job(assess.jobId()).orElseThrow().state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(detail(events(UNRELATED, EventTypes.CI_ASSESSED).getFirst(), "confidence")).isEqualTo("HIGH");
        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).as("nothing is granted before the daemon decides").isEmpty();

        cycle(); // the daemon decides (W1 to W6), the merge is held back so that the state can be looked at

        // criterion 2: the waiver record, one event, one comment, the label
        CiRun waived = run(pr, pr.head()).orElseThrow();
        assertThat(waived.waiverJobId()).hasValue(assess.jobId());
        assertThat(waived.waivedJobsJson().orElseThrow()).contains(LINUX).contains(WINDOWS);
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).hasSize(1);
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_REFUSED)).isEmpty();
        assertThat(comments(pr, "ci-waiver:" + pr.head())).isEqualTo(1);
        assertThat(labels(pr)).contains(Labels.CI_SAFE_TO_MERGE, Labels.REVIEW_APPROVED);
        assertThat(gateway.mergedPulls).isEmpty();
        assertThat(fixJobs(UNRELATED)).as("a granted waiver means no fix").isEmpty();

        gateway.holdMerges = false;
        cycle(); // the squash merge by the daemon despite the failed run

        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.MERGED);
        assertThat(gateway.mergedPulls).containsExactly(String.valueOf(pr.number()));
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).hasSize(1);
        assertThat(comments(pr, "ci-waiver:")).isEqualTo(1);
        assertThat(fixJobs(UNRELATED)).isEmpty();
        assertThat(assessJobs(UNRELATED)).hasSize(1);

        // criterion 9: the daily report shows the assessment, the grant and the waived jobs of the merged PR
        Templates.CiAssessmentReport report = report();
        assertThat(report.assessed()).containsEntry("UNRELATED, HIGH", 1);
        assertThat(report.waiversGranted()).isEqualTo(1);
        assertThat(report.mergedWaivers()).containsExactly(new Templates.MergedWaiver(pr.number(), List.of(LINUX, WINDOWS)));
        assertThat(report.refusals()).isEmpty();
    }

    // ================================================================ (b) (c) (d) no waiver, then the fix path

    @Test
    void c3c4b_aRelatedAssessmentFollowsT8WithTheAssessmentForTheFixJobThenGreenAndMerge() {
        noWaiverFixGreenMerge(RELATED, "RELATED", "W2");
    }

    @Test
    void c3c4c_anInconclusiveAssessmentFollowsT8LikeARelatedOne() {
        noWaiverFixGreenMerge(INCONCLUSIVE, "INCONCLUSIVE", "W2");
    }

    @Test
    void c3c4c_aMediumConfidenceBelowMinConfidenceFollowsT8LikeARelatedOne() {
        noWaiverFixGreenMerge(UNRELATED_MEDIUM, "UNRELATED", "W2");
    }

    @Test
    void c3d_evidenceThatIsInNoLogIsRefusedAsW3AndTheFixPathFollows() {
        noWaiverFixGreenMerge(INVENTED, "UNRELATED", "W3");
    }

    // ================================================================ (e) (f) (h) never assessed

    @Test
    void c5e_aBuildFailureIsNeverAssessedAndGoesStraightToT8() {
        Pr pr = openApprovedPr(UNRELATED);
        ciRun(pr.head(), pr.branch(), "failure", BUILD);

        cycle();

        assertThat(assessJobs(UNRELATED)).isEmpty();
        assertThat(fixJobs(UNRELATED)).hasSize(1);
        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.FIXING);
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).isEmpty();
        assertThat(mergeGate.evaluateG3(pr.number(), pr.head())).as("a build failure is not covered by any waiver").isFalse();
    }

    @Test
    void c5_aCancelledRunIsNeverAssessedAndGetsNoWaiver() {
        Pr pr = openApprovedPr(UNRELATED);
        ciRun(pr.head(), pr.branch(), "cancelled", LINUX);

        cycle();
        cycle();

        assertThat(fixJobs(UNRELATED)).as("a cancelled run is T14, not T8").isEmpty();
        assertThat(store.candidate(UNRELATED).orElseThrow().ciRetriggers()).isEqualTo(1);
        assertThat(assessJobs(UNRELATED)).isEmpty();
        assertThat(evidence.entries()).isEmpty();
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).isEmpty();
        assertThat(mergeGate.evaluateG4(pr.number(), pr.head())).isFalse();
        assertThat(gateway.mergedPulls).isEmpty();
    }

    @Test
    void c5_aTimedOutRunIsRetriggeredAndNeverAssessedOrFixed() {
        Pr pr = openApprovedPr(UNRELATED);
        ciRun(pr.head(), pr.branch(), "timed_out", LINUX);

        cycle();

        assertThat(fixJobs(UNRELATED)).as("a timed-out run is T14, not T8").isEmpty();
        assertThat(assessJobs(UNRELATED)).isEmpty();
        assertThat(store.candidate(UNRELATED).orElseThrow().ciRetriggers()).isEqualTo(1);
        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.REVIEWING);
    }

    @Test
    void c5_aRunThatNeverStartedIsNeverAssessed() {
        Pr pr = openApprovedPr(UNRELATED);

        cycle();
        cycle();

        assertThat(run(pr, pr.head())).isEmpty();
        assertThat(assessJobs(UNRELATED)).isEmpty();
        assertThat(mergeGate.evaluateG4(pr.number(), pr.head())).isFalse();
    }

    @Test
    void c5_theVersionBumpPrWithAFailedTestJobIsNeverAssessedAndNeverWaived() {
        int bumpPr = 77;
        String bumpHead = commit("8000001: Release prep");
        store.run(Durability.NORMAL, w -> w.upsertCiRun(new CiRun(
                bumpPr, bumpHead, java.util.OptionalLong.of(1234), Optional.empty(), Optional.of("completed"),
                Optional.of("failure"), Optional.of("[\"" + LINUX + "\"]"), clock.instant())));

        cycle();
        cycle();

        // the PR is not a candidate: T15 never sees it, no job exists for it, and G4 of the bump train stays false
        assertThat(mergeGate.evaluateG4(bumpPr, bumpHead)).isFalse();
        assertThat(mergeGate.evaluateVersionBump(bumpPr, baseSha, bumpHead, "34", "2026-04-21").allPassed()).isFalse();
        assertThat(store.jobsByState(Set.of(JobState.QUEUED, JobState.RUNNING, JobState.SUCCEEDED)))
                .noneMatch(j -> j.kind() == JobKind.CI_ASSESS);
    }

    @Test
    void c5e_aRunThatFailsABuildAndATestJobIsNotAssessedEither() {
        Pr pr = openApprovedPr(UNRELATED);
        ciRun(pr.head(), pr.branch(), "failure", BUILD, LINUX);

        cycle();

        assertThat(assessJobs(UNRELATED)).isEmpty();
        assertThat(fixJobs(UNRELATED)).hasSize(1);
        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isEmpty();
        assertThat(evidence.entries()).isEmpty();
    }

    @Test
    void c5f_aPrThatIsNotApprovedIsNeverAssessed() {
        String bug = UNRELATED;
        String digits = bug.substring(4);
        String upstreamSha = commit(digits + ": upstream fix");
        mirror.fetchUpstream();
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new NewCandidate(bug, "Fix " + digits, upstreamSha));
            w.updateCandidate(bug, Optional.empty(), jchaos.store.CandidatePatch.status(CandidateStatus.QUEUED));
        });
        cycle();
        String head = commit(digits + ": backport");
        mirror.fetchUpstream();
        finish(store.activeJob(bug, JobKind.AUTHOR).orElseThrow(), """
                {"schema":"jchaos.result.v1","kind":"author","bug_id":"%s","outcome":"READY","head_sha":"%s",
                 "summary":"Ready","build":{"status":"pass"}}""".formatted(bug, head));
        cycle();
        Candidate candidate = store.candidate(bug).orElseThrow();
        assertThat(store.activeJob(bug, JobKind.REVIEW)).as("the review is still to run").isPresent();
        ciRun(head, candidate.branch().orElseThrow(), "failure", LINUX);

        cycle();
        cycle();

        assertThat(assessJobs(bug)).isEmpty();
        assertThat(events(bug, EventTypes.CI_ASSESSED)).isEmpty();
        assertThat(evidence.entries()).isEmpty();
        assertThat(fixJobs(bug)).as("T8 as before").hasSize(1);
    }

    @Test
    void c5f_aPrWhoseReviewAskedForChangesIsNeverAssessedAtThatHead() {
        Pr pr = openApprovedPr(UNRELATED);
        // the reviewer's verdict for this head is overturned: the newest review asks for changes
        store.run(Durability.NORMAL, w -> w.transitionJob(
                store.latestJob(pr.bug(), JobKind.REVIEW).orElseThrow().jobId(), JobState.SUCCEEDED,
                JobPatch.to(JobState.SUCCEEDED).setResultJson("""
                        {"schema":"jchaos.result.v1","kind":"review","bug_id":"%s","outcome":"REQUEST_CHANGES",
                         "summary":"No","findings":[{"severity":"major","file":"a","note":"n"}]}""".formatted(pr.bug()))));
        ciRun(pr.head(), pr.branch(), "failure", LINUX);

        cycle();

        assertThat(assessJobs(pr.bug())).isEmpty();
    }

    @Test
    void c5h_aReleaseBranchWithAFailingTestIsNeverAssessedAndGetsNoWaiver() {
        for (String prefix : List.of("release/", "release-prep/")) {
            String bug = prefix.equals("release/") ? UNRELATED : RELATED;
            Pr pr = openApprovedPr(bug);
            String releaseBranch = prefix + "jdk-11.0.34-" + bug.substring(4);
            store.run(Durability.NORMAL, w -> w.updateCandidate(
                    bug, Optional.empty(), jchaos.store.CandidatePatch.create().setBranch(releaseBranch)));
            gateway.remoteBranchesMap.put(releaseBranch, pr.head());
            ciRun(pr.head(), releaseBranch, "failure", LINUX);

            cycle();
            runJobs();
            cycle();

            assertThat(assessJobs(bug)).as(prefix).isEmpty();
            assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).as(prefix).isEmpty();
            assertThat(events(bug, EventTypes.CI_WAIVER_GRANTED)).as(prefix).isEmpty();
            assertThat(fixJobs(bug)).as(prefix + " T8 only").hasSize(1);
            assertThat(gateway.mergedPulls).as(prefix).isEmpty();
            // a failing release or version-bump branch stays at G4 (strict): no waiver exists to cover the test
            assertThat(mergeGate.evaluateG4(pr.number(), pr.head())).as(prefix).isFalse();
        }
    }

    // ================================================================ (g) a new head carries nothing over

    @Test
    void c6g_aNewHeadAfterTheWaiverStartsANewRunWithNoWaiverAndTheLabelIsRemoved() {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX);
        gateway.holdMerges = true;
        cycle();
        runJobs();
        cycle();
        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isPresent();
        assertThat(labels(pr)).contains(Labels.CI_SAFE_TO_MERGE);

        // a fix, update-branch or retrigger commit: a new head, and its CI run fails again
        String newHead = commit("9000015: a later commit on the PR branch");
        mirror.fetchUpstream();
        gateway.remoteBranchesMap.put(pr.branch(), newHead);
        syncPull(pr, newHead);
        ciRun(newHead, pr.branch(), "failure", LINUX);
        gateway.holdMerges = false;

        cycle();
        cycle();

        assertThat(run(pr, newHead).orElseThrow().waiverJobId()).as("no carry-over to the new head").isEmpty();
        assertThat(run(pr, newHead).orElseThrow().waivedJobsJson()).isEmpty();
        assertThat(mergeGate.evaluateG4(pr.number(), newHead)).isFalse();
        assertThat(labels(pr)).doesNotContain(Labels.CI_SAFE_TO_MERGE);
        assertThat(gateway.mergedPulls).as("the old waiver does not merge the new head").isEmpty();
        assertThat(events(pr.bug(), EventTypes.CI_WAIVER_GRANTED)).hasSize(1);
        assertThat(events(pr.bug(), EventTypes.CI_WAIVER_REFUSED))
                .as("the grant of the old head is not turned into a refusal by the new one")
                .isEmpty();
        assertThat(comments(pr, "ci-waiver:")).isEqualTo(1);
        assertThat(comments(pr, "ci-waiver:" + newHead)).isZero();
    }

    // ================================================================ (i) the budget

    @Test
    void c1i_whenMaxCiAssessmentsIsReachedTheNextFailureGoesToT8Only() {
        reconfigure(Map.of("jchaos.limits.max-ci-assessments", "1"));
        Pr pr = failTests(openApprovedPr(RELATED), LINUX);
        cycle();
        runJobs();
        cycle(); // refused (RELATED), T8 queues the fix
        runJobs(); // the fix job
        cycle();
        String newHead = remoteHead(pr);
        syncPull(pr, newHead);
        approve(pr, newHead);
        ciRun(newHead, pr.branch(), "failure", LINUX);

        cycle();

        assertThat(assessJobs(pr.bug())).as("the budget of one is spent").hasSize(1);
        assertThat(fixJobs(pr.bug())).as("T8 fires at once for the second failure").hasSize(2);
        assertThat(fixJobs(pr.bug()).getLast().state()).isEqualTo(JobState.QUEUED);
        assertThat(status(pr.bug())).isEqualTo(CandidateStatus.FIXING);
        assertThat(run(pr, newHead).orElseThrow().waiverJobId()).isEmpty();
    }

    // ================================================================ (j) a daemon that is killed

    @Test
    void c2j_aDaemonKilledBetweenTheAssessmentAndTheGrantEndsInTheSameStateAsOneThatWasNot() {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX, WINDOWS);
        cycle();
        runJobs();
        assertThat(events(UNRELATED, EventTypes.CI_ASSESSED)).hasSize(1);
        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isEmpty();

        assemble(); // the kill: nothing in memory survives, the state database and the fake GitHub do
        supervisor.recover(false);
        cycle();

        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.MERGED);
        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isPresent();
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).hasSize(1);
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_REFUSED)).isEmpty();
        assertThat(comments(pr, "ci-waiver:")).isEqualTo(1);
        assertThat(gateway.mergedPulls).containsExactly(String.valueOf(pr.number()));
        assertThat(assessJobs(UNRELATED)).hasSize(1);
        assertThat(fixJobs(UNRELATED)).isEmpty();
        assertThat(launched.stream().filter(l -> l.kind().equals("ci-assess"))).as("assessed once").hasSize(1);
    }

    @Test
    void c2j_noDuplicateCommentOrLabelAfterACrashBetweenTheWaiverRecordAndTheComment() {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX);
        gateway.holdMerges = true;
        cycle();
        runJobs();
        gateway.failNextComment = true;

        cycle(); // the waiver is recorded (FULL), then the daemon dies before the comment and the label

        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isPresent();
        assertThat(comments(pr, "ci-waiver:")).isZero();
        assertThat(labels(pr)).doesNotContain(Labels.CI_SAFE_TO_MERGE);

        assemble();
        cycle(); // the restart finishes the step
        cycle();
        assemble(); // and a second restart changes nothing
        cycle();

        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).hasSize(1);
        assertThat(comments(pr, "ci-waiver:")).isEqualTo(1);
        assertThat(labels(pr)).contains(Labels.CI_SAFE_TO_MERGE);
        assertThat(gateway.pullLabelUpdates().stream()
                        .filter(call -> call.labels().contains(Labels.CI_SAFE_TO_MERGE))
                        .map(call -> call.labels())
                        .distinct())
                .as("the label is set to one and the same set")
                .hasSize(1);
        gateway.holdMerges = false;
        cycle();
        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.MERGED);
        assertThat(gateway.mergedPulls).hasSize(1);
    }

    @Test
    void c2j_anAssessmentThatFinishesAfterTheCycleProcessedTheResultsDoesNotStartAFixBeforeItsWaiver() {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX);
        cycle();
        runJobs();
        holdResults = true;

        cycle(); // T8 is evaluated with a finished assessment whose decision is not taken yet

        assertThat(fixJobs(UNRELATED)).as("no fix is queued ahead of the waiver").isEmpty();
        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.REVIEWING);
        holdResults = false;

        cycle();

        assertThat(status(UNRELATED)).isEqualTo(CandidateStatus.MERGED);
        assertThat(fixJobs(UNRELATED)).isEmpty();
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).hasSize(1);
        assertThat(gateway.mergedPulls).containsExactly(String.valueOf(pr.number()));
    }

    // ================================================================ (k) the head moves while the assessment runs

    @Test
    void c3c6k_aHeadThatMovesWhileTheAssessmentRunsRecordsTheResultAndGrantsNoWaiver() {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX, WINDOWS);
        cycle();
        String newHead = commit("9000015: pushed while the assessor works");
        whileAssessing = () -> {
            mirror.fetchUpstream();
            gateway.remoteBranchesMap.put(pr.branch(), newHead);
            syncPull(pr, newHead);
        };

        runJobs();

        Job assess = assessJobs(UNRELATED).getFirst();
        assertThat(assess.state()).isEqualTo(JobState.SUCCEEDED);
        Event assessed = events(UNRELATED, EventTypes.CI_ASSESSED).getFirst();
        assertThat(detail(assessed, "head_sha")).as("the result is recorded for the head that was assessed").isEqualTo(pr.head());
        assertThat(detail(assessed, "outcome")).isEqualTo("UNRELATED");

        cycle();
        cycle();

        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isEmpty();
        assertThat(run(pr, newHead)).as("no run yet for the new head").isEmpty();
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_GRANTED)).isEmpty();
        assertThat(events(UNRELATED, EventTypes.CI_WAIVER_REFUSED)).hasSize(1);
        assertThat(detail(events(UNRELATED, EventTypes.CI_WAIVER_REFUSED).getFirst(), "condition")).isEqualTo("W5");
        assertThat(comments(pr, "ci-waiver:")).isZero();
        assertThat(labels(pr)).doesNotContain(Labels.CI_SAFE_TO_MERGE);
        assertThat(gateway.mergedPulls).isEmpty();
        assertThat(status(UNRELATED)).isNotEqualTo(CandidateStatus.FAILED);
    }

    // ================================================================ criterion 7

    @Test
    void c7_aCiSafeToMergeLabelSetByAHumanHasNoEffectOnTheMergeGateAndIsReverted() {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX);
        gateway.holdMerges = false;
        PullSnapshot open = gateway.pull(pr.number()).orElseThrow();
        Set<String> withHumanLabel = new java.util.HashSet<>(open.labels());
        withHumanLabel.add(Labels.CI_SAFE_TO_MERGE);
        gateway.seedPull(new PullSnapshot(
                open.number(), open.title(), open.body(), open.headRef(), open.headSha(), open.baseRef(), true, false,
                Optional.empty(), withHumanLabel, clock.instant()));

        cycle();
        cycle();

        assertThat(run(pr, pr.head()).orElseThrow().waiverJobId()).isEmpty();
        assertThat(mergeGate.evaluateG4(pr.number(), pr.head())).isFalse();
        assertThat(gateway.mergedPulls).as("the label is not a decision").isEmpty();
        assertThat(labels(pr)).as("the daemon reverts the label to what SQLite says").doesNotContain(Labels.CI_SAFE_TO_MERGE);
    }

    // ================================================================ criterion 8

    @Test
    void c8_theCiAssessContainerHasNoBuildToolingNoCcacheNoBundleNoHarvestAndNoGitHubAccess() throws Exception {
        Pr pr = failTests(openApprovedPr(UNRELATED), LINUX, WINDOWS);
        cycle();

        runJobs();

        Launched assess = launched.stream().filter(l -> l.kind().equals("ci-assess")).findFirst().orElseThrow();
        // the job directory holds only the files of 7.2.5 when the container starts
        assertThat(assess.files()).containsExactlyInAnyOrder("job.json", "ci-failure.log", "ci-run.json", "ci-history.json");
        JsonNode job = JSON.readTree(Files.readString(assess.jobDir().resolve("job.json")));
        assertThat(job.has("build_jobs")).as("no build").isFalse();
        assertThat(job.path("feedback").findValuesAsText("file"))
                .containsExactlyInAnyOrder("ci-failure.log", "ci-run.json", "ci-history.json");
        // no ccache, no host path of the private evidence, only the worktree and the job directory
        jchaos.podman.ContainerSpec spec = assess.spec();
        assertThat(spec.mounts()).extracting(m -> m.containerPath()).doesNotContain("/workspace/ccache");
        assertThat(spec.mounts())
                .filteredOn(m -> !m.containerPath().equals("/workspace/jdk") && !m.containerPath().equals("/workspace/job"))
                .as("the only other mount is the objects of the mirror, read-only")
                .allSatisfy(m -> {
                    assertThat(m.readOnly()).isTrue();
                    assertThat(m.hostPath().toString()).endsWith("mirror.git/objects");
                });
        assertThat(spec.mounts()).extracting(m -> m.hostPath().toString()).noneMatch(p -> p.contains("ccache") || p.contains("ci-evidence"));
        // no GitHub credential: the Bob key only, and no variable or file mentions the GitHub key
        assertThat(spec.passBobApiKey()).isTrue();
        assertThat(spec.env().toString()).doesNotContain(GITHUB_KEY).doesNotContain("GITHUB");
        try (Stream<Path> files = Files.walk(home.resolve("jobs"))) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                assertThat(Files.readString(file, StandardCharsets.ISO_8859_1)).as(file.toString()).doesNotContain(GITHUB_KEY);
            }
        }
        // no route to GitHub: the internal network, the proxy, and no GitHub host on the allowlist
        assertThat(spec.network()).hasValue(config.network().name());
        assertThat(spec.env()).containsEntry("HTTPS_PROXY", config.proxy().url());
        assertThat(config.proxy().allowedHosts()).noneMatch(host -> host.contains("github"));
        // no bundle and no harvest: the worktree is at the head, clean, and the daemon read only result.json
        Path jobDir = assess.jobDir();
        assertThat(jobDir.resolve("result.bundle")).doesNotExist();
        assertThat(jobDir.resolve("result.json")).exists();
        assertThat(store.job(assessJobs(UNRELATED).getFirst().jobId()).orElseThrow().state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(events(UNRELATED, EventTypes.CI_ASSESSED)).hasSize(1);
        assertThat(store.eventsOf(UNRELATED, 1000)).extracting(Event::type).doesNotContain(EventTypes.RESULT_REJECTED);
        assertThat(mirror.resolve("refs/jchaos/" + assessJobs(UNRELATED).getFirst().jobId())).isEmpty();
        assertThat(remoteHead(pr)).isEqualTo(pr.head());
        assertThat(gateway.pushedBranches).as("an assessment never changes a branch").hasSize(1);
    }

    // ================================================================ criterion 4: a failed ci-assess job

    @Test
    void c4_aFailedAssessJobIsUnavailableAndFollowsT8WithoutFailingTheCandidate() throws Exception {
        Pr pr = failTests(openApprovedPr("JDK-9000019"), LINUX);
        cycle();

        // the stub writes a truncated result.json (scenario ci_assess_malformed) on every attempt
        runJobs();
        for (int attempt = 0; attempt < 5 && assessJobs(pr.bug()).getFirst().state() != JobState.FAILED; attempt++) {
            clock.advance(Duration.ofHours(1));
            runJobs();
        }

        assertThat(assessJobs(pr.bug()).getFirst().state()).isEqualTo(JobState.FAILED);
        assertThat(events(pr.bug(), EventTypes.CI_ASSESS_UNAVAILABLE)).hasSize(1);
        assertThat(report().unavailable()).isEqualTo(1);
        cycle();
        assertThat(fixJobs(pr.bug())).as("T8 at once").hasSize(1);
        assertThat(status(pr.bug())).isEqualTo(CandidateStatus.FIXING);
        assertThat(store.candidate(pr.bug()).orElseThrow().failureReason()).isEmpty();
        assertThat(events(pr.bug(), EventTypes.CI_WAIVER_GRANTED)).isEmpty();
        assertThat(assessJobs(pr.bug())).as("no second assessment of the same run").hasSize(1);
    }
}
