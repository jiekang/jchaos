package jchaos.supervisor;

import static jchaos.fakes.GitFixture.git;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.config.Secrets;
import jchaos.fakes.GitFixture;
import jchaos.fakes.MutableClock;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.GitCommand;
import jchaos.git.GitIdentity;
import jchaos.git.GitMirrorManager;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorLock;
import jchaos.git.SafeDelete;
import jchaos.git.WorktreeBase;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.podman.ContainerSpec;
import jchaos.result.JobContract;
import jchaos.result.JobInput;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.DailyStats;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.FinishedJob;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.FakePodman.Exit;
import jchaos.watch.CiEvidence;
import jchaos.watch.CiEvidenceStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ContainerSupervisor} with real SQLite, a real mirror and intake repository (local bare repositories
 * stand for GitHub), and a {@link FakePodman} whose containers run a scripted agent on the real directories.
 */
class ContainerSupervisorTest {

    private static final String BUG = "JDK-8212345";
    private static final String GITHUB_KEY = "ghp_0123456789abcdefghijklmnopqrstuvwxyz";
    private static final String BOB_KEY = "bob-key-value-1234567890";
    private static final String BRANCH = "backport/JDK-8212345";
    private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");

    @TempDir
    Path tmp;

    Path home;
    Path origin;
    String originSha;
    String upstreamSha;
    MutableClock clock;
    JchaosConfig config;
    SqliteStateStore store;
    GitMirrorManager mirror;
    IntakeRepository intake;
    FakePodman podman;
    ContainerSupervisor supervisor;
    int seq;

    @BeforeEach
    void setUp() throws IOException {
        GitFixture.assumeGit();
        home = tmp.resolve("home");
        Files.createDirectories(home);
        origin = remote("origin-src", "origin.git", "class Main {}\n");
        Path upstream = remote("upstream-src", "upstream.git", "class Up {}\n");
        git(origin, "branch", BRANCH, "master");
        originSha = git(origin, "rev-parse", "refs/heads/master").strip();
        upstreamSha = git(upstream, "rev-parse", "refs/heads/master").strip();
        clock = new MutableClock(T0);
        build(Map.of());
    }

    /** (Re)builds the supervisor with a configuration; the store, the mirror and the fake Podman persist per call. */
    private void build(Map<String, String> overrides) {
        if (store != null) {
            store.close();
        }
        config = TestConfig.of(home, overrides);
        store = SqliteStateStore.open(home.resolve("state.db"), clock);
        DefaultProcessRunner runner = new DefaultProcessRunner(clock);
        MirrorLock lock = new MirrorLock();
        mirror = new GitMirrorManager(
                home,
                "master",
                new GitMirrorManager.Remote(origin.toString(), GitCommand.Protocol.FILE),
                new GitMirrorManager.Remote(tmp.resolve("upstream.git").toString(), GitCommand.Protocol.FILE),
                Optional::empty,
                runner,
                lock,
                clock);
        mirror.ensureMirror();
        mirror.fetchUpstream();
        intake = new IntakeRepository(runner, home, lock);
        if (podman == null) {
            podman = new FakePodman(clock);
        }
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
    }

    @AfterEach
    void close() {
        if (store != null) {
            store.close();
        }
    }

    private Path remote(String work, String bare, String source) throws IOException {
        Path w = Files.createDirectories(tmp.resolve(work));
        git(w, "init", "--quiet", "--initial-branch=master");
        GitFixture.write(w, "src/Main.java", source);
        git(w, "add", "-A");
        git(w, "commit", "--quiet", "-m", "8300001: first");
        Path b = tmp.resolve(bare);
        git(tmp, "clone", "--quiet", "--bare", w.toString(), b.toString());
        return b;
    }

    // ---- helpers

    private String newJob(JobKind kind) {
        String id = "01HZ0000000000000000000" + String.format("%03d", ++seq);
        String bug = kind == JobKind.RELEASE ? "jdk-11.0.34-ga" : BUG;
        store.run(Durability.NORMAL, w -> w.insertJob(new NewJob(id, bug, kind, "fp-" + id)));
        return id;
    }

    private Job job(String id) {
        return store.job(id).orElseThrow();
    }

    private LaunchRequest authorRequest(String id) {
        JobInput input = JobInput.of(id, JobKind.AUTHOR, BUG, job(id).attempt(), 2, 90, upstreamSha)
                .withBranch(BRANCH, originSha);
        return LaunchRequest.agent(input, new WorktreeBase.BaseTip());
    }

    private LaunchRequest triageRequest(String id) {
        return LaunchRequest.agent(
                JobInput.of(id, JobKind.TRIAGE, BUG, job(id).attempt(), 2, 15, upstreamSha), new WorktreeBase.BaseTip());
    }

    private LaunchRequest fixRequest(String id, int retriggersLeft) {
        JobInput input = JobInput.of(id, JobKind.FIX, BUG, job(id).attempt(), 2, 60, upstreamSha)
                .withBranch(BRANCH, originSha)
                .withPr(originSha, 12)
                .withFix(retriggersLeft, List.of(new JobInput.Feedback("ci", "ci-failure.log")));
        return new LaunchRequest(input, new WorktreeBase.Branch(BRANCH), Map.of("ci-failure.log", "boom\n"), Optional.empty());
    }

    private LaunchRequest releaseRequest(String id) {
        JobInput input = JobInput.of(id, JobKind.RELEASE, "jdk-11.0.34-ga", job(id).attempt(), 2, 120, upstreamSha);
        return new LaunchRequest(
                input,
                new WorktreeBase.Detached(originSha),
                Map.of(),
                Optional.of(new LaunchRequest.ReleaseVersion("11.0.34", "2026-04-21")));
    }

    private String launchAuthor() {
        String id = newJob(JobKind.AUTHOR);
        assertThat(supervisor.launch(authorRequest(id))).isEqualTo(LaunchResult.STARTED);
        return id;
    }

    private static String authorResult(String head) {
        return """
                {"schema":"jchaos.result.v1","kind":"author","bug_id":"%s","outcome":"READY","head_sha":"%s",
                 "summary":"Backported cleanly.","adaptations":[],"build":{"status":"pass"},
                 "tests":{"status":"pass","targets":["a.java"]}}""".formatted(BUG, head);
    }

    private static final String TRIAGE_ACCEPT = """
            {"schema":"jchaos.result.v1","kind":"triage","bug_id":"%s","outcome":"ACCEPT","security":false,
             "summary":"Clean fix."}""".formatted(BUG);

    private static final String FIX_CI_UNRELATED = """
            {"schema":"jchaos.result.v1","kind":"fix","bug_id":"%s","outcome":"CI_UNRELATED","summary":"Flaky."}"""
            .formatted(BUG);

    /** What the agent and the entrypoint do for an author job that works: a commit by jchaos, a bundle, a result. */
    private FakePodman.Script commits(Map<String, String> files, String message) {
        return (spec, workspace, jobDir) -> {
            String head = commitIn(workspace, files, message, "jchaos", "jchaos@users.noreply.github.com");
            String base = git(workspace, "rev-parse", "HEAD~1").strip();
            git(workspace, "bundle", "create", "--quiet", jobDir.resolve("result.bundle").toString(), base + "..HEAD");
            Files.writeString(jobDir.resolve("result.json"), authorResult(head));
            return Exit.exited(0);
        };
    }

    private static String commitIn(Path workspace, Map<String, String> files, String message, String name, String email)
            throws IOException {
        for (Map.Entry<String, String> file : files.entrySet()) {
            GitFixture.write(workspace, file.getKey(), file.getValue());
        }
        Map<String, String> identity = Map.of(
                "GIT_AUTHOR_NAME", name, "GIT_AUTHOR_EMAIL", email, "GIT_COMMITTER_NAME", name, "GIT_COMMITTER_EMAIL", email);
        GitFixture.run(workspace, identity, "add", "-A");
        GitFixture.run(workspace, identity, "commit", "--quiet", "-m", message);
        return git(workspace, "rev-parse", "HEAD").strip();
    }

    private void tick() {
        supervisor.tick();
    }

    private List<String> eventTypes(String id) {
        return store.eventsOf(job(id).bugId(), 200).stream()
                .filter(e -> e.jobId().filter(id::equals).isPresent())
                .map(Event::type)
                .toList()
                .reversed();
    }

    private Event lastEvent(String id, String type) {
        return store.eventsOf(job(id).bugId(), 200).stream()
                .filter(e -> e.jobId().filter(id::equals).isPresent() && e.type().equals(type))
                .findFirst()
                .orElseThrow();
    }

    private Path jobDir(String id) {
        return home.resolve("jobs").resolve(id);
    }

    private Path worktree(String id) {
        return home.resolve("worktrees").resolve(id);
    }

    private void bobLog(Path jobDir, String... lines) throws IOException {
        Files.writeString(jobDir.resolve("bob.jsonl"), String.join("\n", lines) + "\n");
    }

    // ---- launching

    @Test
    void launchProvisionsTheWorkspaceAndStartsTheContainer() throws IOException {
        String id = launchAuthor();

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.RUNNING);
        assertThat(job.containerId()).contains("container-1");
        assertThat(job.startedAt()).contains(T0);
        assertThat(job.leaseUntil()).contains(T0.plus(config.supervisor().interval().multipliedBy(6)));
        assertThat(job.worktreePath()).contains(worktree(id).toString());
        assertThat(worktree(id).resolve("src/Main.java")).exists();
        assertThat(JobContract.validateJob(Files.readString(jobDir(id).resolve("job.json")))).isEmpty();
        assertThat(store.dailyStats(java.time.LocalDate.of(2026, 3, 1))).isPresent();

        ContainerSpec spec = podman.runs.getFirst();
        assertThat(spec.name()).isEqualTo("jchaos-" + id);
        assertThat(spec.image()).isEqualTo("jchaos-agent:test");
        assertThat(spec.mounts()).extracting(m -> m.containerPath()).contains("/workspace/jdk", "/workspace/job", "/workspace/ccache");
        assertThat(spec.env())
                .containsEntry("JOB_KIND", "author")
                .containsEntry("BOB_MAX_TURNS", "300")
                .containsEntry("BOB_MAX_COST", "50.0")
                .containsEntry("HTTPS_PROXY", "http://jchaos-proxy:3128")
                .containsEntry("JOBS", "2");
        assertThat(spec.network()).contains("jchaos-agents");
        assertThat(spec.passBobApiKey()).isTrue();
        assertThat(spec.cpus()).isEqualTo(2);
        assertThat(spec.memoryGb()).isEqualTo(9);

        Event started = lastEvent(id, EventTypes.JOB_STARTED);
        assertThat(started.detailJson().orElseThrow()).contains("\"base_sha\":\"" + originSha + "\"");
    }

    @Test
    void jobJsonCarriesTheCommitTheWorkspaceReallyStartedAt() throws IOException {
        String id = newJob(JobKind.AUTHOR);
        JobInput stale = JobInput.of(id, JobKind.AUTHOR, BUG, 1, 2, 90, upstreamSha)
                .withBranch(BRANCH, "f".repeat(40));

        supervisor.launch(LaunchRequest.agent(stale, new WorktreeBase.BaseTip()));

        assertThat(Files.readString(jobDir(id).resolve("job.json"))).contains(originSha).doesNotContain("f".repeat(40));
    }

    @Test
    void triageGetsNoCcacheAndAFixGetsItsFeedbackFiles() throws IOException {
        String triage = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(triage));
        assertThat(podman.runs.getFirst().mounts()).extracting(m -> m.containerPath()).doesNotContain("/workspace/ccache");
        assertThat(podman.runs.getFirst().env()).containsEntry("BOB_MAX_TURNS", "60");

        String fix = newJob(JobKind.FIX);
        supervisor.launch(fixRequest(fix, 2));
        assertThat(jobDir(fix).resolve("ci-failure.log")).hasContent("boom\n");
        assertThat(Files.readString(jobDir(fix).resolve("job.json"))).contains("\"ci_retriggers_left\":2");
        assertThat(lastEvent(fix, EventTypes.JOB_STARTED).detailJson().orElseThrow()).contains("\"ci_retriggers_left\":2");
    }

    @Test
    void aLaunchCopiesThePrivateCiEvidenceIntoTheJobDirectoryAndNeverMountsIt() throws IOException {
        CiEvidenceStore evidence = new CiEvidenceStore(config);
        evidence.write(12, originSha, 987, new CiEvidence("failure log\n", "{\"run_id\":987}\n", "{\"jobs\":[]}\n"));
        Map<String, String> files = evidence.launchFiles(12, originSha, 987).orElseThrow();
        String fix = newJob(JobKind.FIX);
        JobInput input = JobInput.of(fix, JobKind.FIX, BUG, job(fix).attempt(), 2, 60, upstreamSha)
                .withBranch(BRANCH, originSha)
                .withPr(originSha, 12)
                .withFix(0, List.of(
                        new JobInput.Feedback("ci", "ci-failure.log"),
                        new JobInput.Feedback("ci", "ci-run.json"),
                        new JobInput.Feedback("ci", "ci-history.json")));

        assertThat(supervisor.launch(new LaunchRequest(input, new WorktreeBase.Branch(BRANCH), files, Optional.empty())))
                .isEqualTo(LaunchResult.STARTED);

        Path privateDirectory = evidence.directory(12, originSha, 987);
        for (String name : List.of("ci-failure.log", "ci-run.json", "ci-history.json")) {
            assertThat(Files.readAllBytes(jobDir(fix).resolve(name)))
                    .isEqualTo(Files.readAllBytes(privateDirectory.resolve(name)));
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(jobDir(fix).resolve(name))))
                    .isEqualTo("rw-------");
            assertThat(Files.isSameFile(jobDir(fix).resolve(name), privateDirectory.resolve(name))).isFalse();
        }
        assertThat(podman.runs.getFirst().mounts())
                .extracting(m -> m.hostPath().toString())
                .noneMatch(path -> path.contains("ci-evidence"));
        assertThat(Files.readString(jobDir(fix).resolve("job.json")))
                .contains("ci-failure.log")
                .contains("ci-run.json")
                .contains("ci-history.json");
    }

    @Test
    void theTickRunsTheCiEvidenceSweepAtMostEveryFiveMinutes() {
        int[] runs = {0};
        CiEvidenceSweep counting = new CiEvidenceSweep(new CiEvidenceStore(config), null, config) {
            @Override
            public int run(Instant now) {
                runs[0]++;
                return 0;
            }
        };
        supervisor = new ContainerSupervisor(store, mirror, podman, intake, config, new Secrets() {
            @Override
            public String githubApiKey() {
                return GITHUB_KEY;
            }

            @Override
            public String bobApiKey() {
                return BOB_KEY;
            }
        }, clock, counting);

        tick();
        clock.advance(Duration.ofMinutes(4));
        tick();
        assertThat(runs[0]).isEqualTo(1);

        clock.advance(Duration.ofMinutes(1));
        tick();
        assertThat(runs[0]).isEqualTo(2);
    }

    @Test
    void aReleaseJobHasNoNetworkNoSecretNoJobJsonAndTheVersion() {
        String id = newJob(JobKind.RELEASE);

        assertThat(supervisor.launch(releaseRequest(id))).isEqualTo(LaunchResult.STARTED);

        ContainerSpec spec = podman.runs.getFirst();
        assertThat(spec.network()).isEmpty();
        assertThat(spec.passBobApiKey()).isFalse();
        assertThat(spec.env())
                .containsEntry("RELEASE_VERSION", "11.0.34")
                .containsEntry("RELEASE_DATE", "2026-04-21")
                .doesNotContainKey("BOB_MAX_TURNS")
                .doesNotContainKey("HTTPS_PROXY");
        assertThat(jobDir(id).resolve("job.json")).doesNotExist();
        assertThat(spec.mounts()).extracting(m -> m.containerPath()).doesNotContain("/workspace/ccache");
    }

    @Test
    void aJobThatIsNotQueuedOrNotDueIsNotLaunched() {
        String id = newJob(JobKind.AUTHOR);
        LaunchRequest request = authorRequest(id);
        store.run(Durability.NORMAL, w -> w.transitionJob(id, JobState.QUEUED, JobPatch.to(JobState.QUEUED).setNotBefore(T0.plusSeconds(60))));
        assertThat(supervisor.launch(request)).isEqualTo(LaunchResult.NOT_QUEUED);

        clock.advance(Duration.ofSeconds(61));
        assertThat(supervisor.launch(request)).isEqualTo(LaunchResult.STARTED);
        assertThat(supervisor.launch(request)).isEqualTo(LaunchResult.NOT_QUEUED);
        assertThat(podman.runs).hasSize(1);
    }

    @Test
    void aCancelledJobIsNotLaunched() {
        String id = newJob(JobKind.AUTHOR);
        store.run(Durability.NORMAL, w -> w.transitionJob(id, JobState.QUEUED, JobPatch.to(JobState.CANCELLED)));

        assertThat(supervisor.launch(authorRequest(id))).isEqualTo(LaunchResult.NOT_QUEUED);
        assertThat(podman.runs).isEmpty();
        assertThat(worktree(id)).doesNotExist();
    }

    @Test
    void aRequestThatDoesNotMatchTheJobIsRefused() {
        String id = newJob(JobKind.AUTHOR);
        JobInput other = JobInput.of(id, JobKind.AUTHOR, "JDK-8999999", 1, 2, 90, upstreamSha).withBranch(BRANCH, originSha);

        assertThatThrownBy(() -> supervisor.launch(LaunchRequest.agent(other, new WorktreeBase.BaseTip())))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
    }

    @Test
    void anInvalidJobJsonIsRefusedAndTheJobStaysQueued() {
        String id = newJob(JobKind.AUTHOR);
        JobInput noBranch = JobInput.of(id, JobKind.AUTHOR, BUG, 1, 2, 90, upstreamSha);

        assertThatThrownBy(() -> supervisor.launch(LaunchRequest.agent(noBranch, new WorktreeBase.BaseTip())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("job.json");
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(worktree(id)).doesNotExist();
        assertThat(podman.runs).isEmpty();
    }

    @Test
    void whenPodmanCannotStartTheJobIsLostWithoutConsumingAnAttempt() {
        podman.failRun = true;
        String id = newJob(JobKind.AUTHOR);

        assertThat(supervisor.launch(authorRequest(id))).isEqualTo(LaunchResult.START_FAILED);

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.LOST);
        assertThat(job.attempt()).isEqualTo(1);
        assertThat(worktree(id)).doesNotExist();
        assertThat(eventTypes(id)).contains(EventTypes.JOB_STARTED, EventTypes.JOB_LOST);
        assertThat(eventTypes(id)).doesNotContain(EventTypes.CONTAINER_CRASH);

        tick();
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
    }

    // ---- the loop while a container runs

    @Test
    void aRunningContainerRenewsItsLease() {
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = launchAuthor();

        clock.advance(Duration.ofSeconds(20));
        tick();

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.RUNNING);
        assertThat(job.leaseUntil()).contains(T0.plusSeconds(20).plus(config.supervisor().interval().multipliedBy(6)));
        assertThat(podman.kills).isEmpty();
    }

    @Test
    void aContainerPastItsTimeoutIsKilledAndTheAttemptFails() {
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = launchAuthor();

        clock.advance(Duration.ofMinutes(91));
        tick();

        assertThat(podman.kills).containsExactly("jchaos-" + id);
        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.QUEUED);
        assertThat(job.attempt()).isEqualTo(2);
        assertThat(job.failureReason()).contains("TIMEOUT");
        assertThat(job.notBefore()).contains(clock.instant().plus(Duration.ofMinutes(5)));
        assertThat(podman.exists("jchaos-" + id)).isFalse();
        assertThat(worktree(id)).doesNotExist();
    }

    @Test
    void aRunningJobWithoutAContainerIsLostOnlyWhenItsLeaseHasExpired() {
        String id = newJob(JobKind.AUTHOR);
        store.run(Durability.FULL, w -> w.transitionJob(
                id, JobState.QUEUED, JobPatch.to(JobState.RUNNING).setStartedAt(T0).setLeaseUntil(T0.plusSeconds(30))));

        tick();
        assertThat(job(id).state()).isEqualTo(JobState.RUNNING);

        clock.advance(Duration.ofSeconds(31));
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
        assertThat(eventTypes(id)).contains(EventTypes.JOB_LOST, EventTypes.JOB_QUEUED);
    }

    @Test
    void aContainerThatVanishedIsLostAtOnce() {
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = launchAuthor();
        podman.forget("jchaos-" + id);

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(lastEvent(id, EventTypes.JOB_LOST).detailJson().orElseThrow()).contains("CONTAINER_MISSING");
        assertThat(lastEvent(id, EventTypes.CONTAINER_CRASH).detailJson().orElseThrow())
                .contains("\"failure_reason\":\"CONTAINER_MISSING\"", "\"oom_killed\":false");
        assertThat(worktree(id)).doesNotExist();
        assertThat(jobDir(id)).doesNotExist();
    }

    // ---- reaping: success

    @Test
    void anAuthorThatCommittedSucceedsAndItsCommitReachesTheMirror() throws IOException {
        podman.script = commits(Map.of("src/Fix.java", "class Fix {}\n"), "8212345: fix");
        podman.logs = "some stderr";
        String id = launchAuthor();

        tick();

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job.exitCode()).isEqualTo(OptionalInt.of(0));
        assertThat(job.finishedAt()).contains(T0);
        assertThat(job.resultJson()).get().asString().contains("READY");
        assertThat(job.failureReason()).isEmpty();
        assertThat(job.containerId()).isEmpty();
        assertThat(job.worktreePath()).isEmpty();
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
        assertThat(mirror.subject(mirror.resolve(IntakeRepository.mirrorRef(id)).orElseThrow())).contains("8212345: fix");
        assertThat(worktree(id)).doesNotExist();
        assertThat(intake.path(id)).doesNotExist();
        assertThat(jobDir(id).resolve("result.json")).exists();
        assertThat(jobDir(id).resolve("container-stderr.log")).hasContent("some stderr");
        assertThat(jobDir(id).resolve("inspect.json")).exists();
        assertThat(podman.removed).contains("jchaos-" + id);
        assertThat(eventTypes(id)).containsSubsequence(EventTypes.JOB_STARTED, EventTypes.JOB_SUCCEEDED, EventTypes.RESULT_ACCEPTED);
    }

    @Test
    void aTriageResultNeedsNoBundle() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), TRIAGE_ACCEPT);
            return Exit.exited(0);
        };
        String id = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(id));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(intake.path(id)).doesNotExist();
    }

    @Test
    void theCostOfEachReapedJobIsAddedToTheDailyStatsFromTheResultLineOfBobJsonl() {
        podman.script = (spec, workspace, jobDir) -> {
            bobLog(jobDir,
                    "{\"type\":\"message\",\"role\":\"assistant\",\"content\":\"x\"}",
                    "{\"type\":\"result\",\"status\":\"success\",\"stats\":{\"session_costs\":0.5,\"max_cost\":5,\"tool_calls\":7}}");
            Files.writeString(jobDir.resolve("result.json"), TRIAGE_ACCEPT);
            return Exit.exited(0);
        };
        String first = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(first));
        podman.script = (spec, workspace, jobDir) -> {
            bobLog(jobDir, "{\"type\":\"result\",\"status\":\"success\",\"stats\":{\"session_costs\":0.25}}");
            return Exit.exited(3); // a failed attempt used Bobcoins as well
        };
        supervisor.launch(authorRequest(newJob(JobKind.AUTHOR)));

        tick();

        DailyStats stats = store.dailyStats(java.time.LocalDate.of(2026, 3, 1)).orElseThrow();
        assertThat(stats.jobsStarted()).isEqualTo(2);
        assertThat(stats.costUsed()).isEqualTo(OptionalDouble.of(0.75));
        assertThat(stats.tokensUsed()).isEmpty();
        assertThat(stats.turnsUsed()).isEmpty();
    }

    @Test
    void aJobWithoutAResultLineInBobJsonlLeavesTheCostEmpty() {
        podman.script = (spec, workspace, jobDir) -> {
            bobLog(jobDir, "{\"type\":\"message\",\"role\":\"assistant\",\"content\":\"x\"}", "not json");
            Files.writeString(jobDir.resolve("result.json"), TRIAGE_ACCEPT);
            return Exit.exited(0);
        };
        String id = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(id));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(store.dailyStats(java.time.LocalDate.of(2026, 3, 1)).orElseThrow().costUsed()).isEmpty();
    }

    @Test
    void aReleaseJobSucceedsOnExitZeroWithoutAResultFile() {
        podman.script = (spec, workspace, jobDir) -> Exit.exited(0);
        String id = newJob(JobKind.RELEASE);
        supervisor.launch(releaseRequest(id));

        tick();

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job.resultJson()).isEmpty();
    }

    @Test
    void aReleaseJobThatFailsConsumesAnAttempt() {
        podman.script = (spec, workspace, jobDir) -> Exit.exited(2);
        String id = newJob(JobKind.RELEASE);
        supervisor.launch(releaseRequest(id));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(2);
        assertThat(job(id).failureReason()).contains("NON_ZERO_EXIT_2");
    }

    // ---- reaping: failures

    @Test
    void aNonZeroExitFails() {
        podman.script = (spec, workspace, jobDir) -> Exit.exited(3);
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("NON_ZERO_EXIT_3");
        assertThat(job(id).exitCode()).isEqualTo(OptionalInt.of(3));
        assertThat(lastEvent(id, EventTypes.JOB_FAILED).detailJson().orElseThrow())
                .contains("\"will_retry\":true", "\"attempt\":1");
    }

    @Test
    void anOutOfMemoryKillIsOomKilled() {
        podman.script = (spec, workspace, jobDir) -> Exit.killedByOom();
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("OOM_KILLED");
        assertThat(lastEvent(id, EventTypes.CONTAINER_CRASH).detailJson().orElseThrow())
                .contains("\"oom_killed\":true", "\"failure_reason\":\"OOM_KILLED\"", "\"container_id\"");
        assertThat(lastEvent(id, EventTypes.CONTAINER_CRASH).bugId()).contains(BUG);
    }

    @Test
    void aNonZeroExitWritesAContainerCrashEvent() {
        podman.script = (spec, workspace, jobDir) -> Exit.exited(3);
        String id = launchAuthor();

        tick();

        assertThat(lastEvent(id, EventTypes.CONTAINER_CRASH).detailJson().orElseThrow())
                .contains("\"exit_code\":3", "\"oom_killed\":false", "\"failure_reason\":\"NON_ZERO_EXIT_3\"");
    }

    @Test
    void aTimeoutAndASuccessWriteNoContainerCrashEvent() {
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = launchAuthor();

        clock.advance(Duration.ofMinutes(91));
        tick();

        assertThat(job(id).failureReason()).contains("TIMEOUT");
        assertThat(eventTypes(id)).doesNotContain(EventTypes.CONTAINER_CRASH);
    }

    @Test
    void aTurnLimitIsLimitReached() {
        podman.script = (spec, workspace, jobDir) -> {
            bobLog(jobDir,
                    "{\"type\":\"error\",\"severity\":\"error\",\"message\":\"The task reached the maximum of 3 turns.\"}",
                    "{\"type\":\"result\",\"status\":\"success\",\"stats\":{}}");
            return Exit.exited(0);
        };
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("LIMIT_REACHED");
    }

    @Test
    void exitZeroWithoutAResultIsInvalid() {
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
    }

    @Test
    void aResultThatIsTooLargeIsTreatedAsMissing() {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), "x".repeat(ContainerSupervisor.MAX_RESULT_BYTES + 1));
            return Exit.exited(0);
        };
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
    }

    @Test
    void aResultThatIsALinkIsNeverFollowed() {
        Path secret = tmp.resolve("host-secret.json");
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(secret, TRIAGE_ACCEPT);
            Files.createSymbolicLink(jobDir.resolve("result.json"), secret);
            return Exit.exited(0);
        };
        String id = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(id));

        tick();

        assertThat(job(id).state()).isNotEqualTo(JobState.SUCCEEDED);
        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
    }

    @Test
    void aReadyResultWithoutABundleIsInvalid() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), authorResult(originSha));
            return Exit.exited(0);
        };
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow()).contains("BUNDLE_MISSING");
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    @Test
    void aBundleByAnotherIdentityIsRejected() {
        podman.script = (spec, workspace, jobDir) -> {
            String head = commitIn(workspace, Map.of("a.txt", "a"), "x", "Mallory", "mallory@example.com");
            git(workspace, "bundle", "create", "--quiet", jobDir.resolve("result.bundle").toString(), originSha + "..HEAD");
            Files.writeString(jobDir.resolve("result.json"), authorResult(head));
            return Exit.exited(0);
        };
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow()).contains("BAD_IDENTITY");
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    private static final GitIdentity BOT = GitIdentity.forBot("jchaos-app", 42L);

    /** An author job that the daemon started with {@code identity}. */
    private String launchAuthorAs(GitIdentity identity) {
        String id = newJob(JobKind.AUTHOR);
        LaunchRequest request = authorRequest(id);
        request = new LaunchRequest(
                request.input().withGitIdentity(identity), request.base(), request.files(), request.release());
        assertThat(supervisor.launch(request)).isEqualTo(LaunchResult.STARTED);
        return id;
    }

    /** What an agent does: commit as {@code name <email>}, bundle, and write a result. */
    private FakePodman.Script commitsAs(String name, String email) {
        return (spec, workspace, jobDir) -> {
            String head = commitIn(workspace, Map.of("src/Fix.java", "class Fix {}\n"), "8212345: fix", name, email);
            String base = git(workspace, "rev-parse", "HEAD~1").strip();
            git(workspace, "bundle", "create", "--quiet", jobDir.resolve("result.bundle").toString(), base + "..HEAD");
            Files.writeString(jobDir.resolve("result.json"), authorResult(head));
            return Exit.exited(0);
        };
    }

    @Test
    void jchaosIsRecordedInTheJobStartedEventWhenTheInputNamesNoIdentity() throws IOException {
        String id = launchAuthor();

        assertThat(lastEvent(id, EventTypes.JOB_STARTED).detailJson().orElseThrow())
                .contains("\"git_identity\":{\"name\":\"jchaos\",\"email\":\"jchaos@users.noreply.github.com\"}");
        assertThat(Files.readString(jobDir(id).resolve("job.json"))).doesNotContain("git_identity");
    }

    @Test
    void theBotIdentityIsRecordedInTheJobStartedEventAndHandedToTheAgent() throws IOException {
        String id = launchAuthorAs(BOT);

        assertThat(lastEvent(id, EventTypes.JOB_STARTED).detailJson().orElseThrow())
                .contains("\"base_sha\":\"" + originSha + "\"")
                .contains("\"git_identity\":{\"name\":\"jchaos-app[bot]\","
                        + "\"email\":\"42+jchaos-app[bot]@users.noreply.github.com\"}");
        assertThat(Files.readString(jobDir(id).resolve("job.json")))
                .contains("\"git_identity\":{\"name\":\"jchaos-app[bot]\"");
    }

    @Test
    void aBundleByTheIdentityRecordedForTheJobIsAccepted() {
        podman.script = commitsAs(BOT.name(), BOT.email());
        String id = launchAuthorAs(BOT);

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
    }

    @Test
    void aJobStartedAsTheBotIsRejectedForJchaosCommitsAndTheMessageNamesTheExpectedIdentity() {
        podman.script = commitsAs("jchaos", "jchaos@users.noreply.github.com");
        String id = launchAuthorAs(BOT);

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow())
                .contains("BAD_IDENTITY")
                .contains("jchaos-app[bot]");
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    @Test
    void aJobStartedAsJchaosIsStillCheckedAgainstJchaosWhateverTheModeIsNow() {
        podman.script = commitsAs(BOT.name(), BOT.email());
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow())
                .contains("BAD_IDENTITY")
                .contains("jchaos <jchaos@users.noreply.github.com>");
    }

    @Test
    void anAgentCannotChooseItsIdentityByRewritingJobJson() {
        podman.script = (spec, workspace, jobDir) -> {
            String rewritten = Files.readString(jobDir.resolve("job.json")).replace("jchaos-app[bot]", "Mallory");
            Files.writeString(jobDir.resolve("job.json"), rewritten);
            return commitsAs("Mallory", "mallory@example.com").run(spec, workspace, jobDir);
        };
        String id = launchAuthorAs(BOT);

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow()).contains("BAD_IDENTITY");
    }

    @Test
    void aJobStartedEventWithoutAnIdentityMeansJchaos() {
        podman.script = commitsAs("jchaos", "jchaos@users.noreply.github.com");
        String id = launchAuthorAs(BOT);
        // an event of a job that started before the identity was recorded: newer than the real one, so it is the one read
        store.run(Durability.FULL, w -> w.appendEvent(jchaos.store.NewEvent.of(EventTypes.JOB_STARTED)
                .bug(BUG)
                .job(id)
                .with("kind", "author")
                .with("attempt", 1)
                .with("base_sha", originSha)));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();
    }

    @Test
    void aBundleThatTouchesAWorkflowIsRejected() {
        podman.script = commits(Map.of(".github/workflows/x.yml", "on: push\n"), "x");
        String id = launchAuthor();

        tick();

        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow()).contains("FORBIDDEN_PATH");
    }

    @Test
    void aSecretInTheChangeIsRejectedAndNeverRepeatedInAnEvent() {
        podman.script = commits(Map.of("src/Leak.java", "String k = \"" + BOB_KEY + "\";\n"), "x");
        String id = launchAuthor();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        for (Event event : store.eventsOf(BUG, 200)) {
            assertThat(event.detailJson().orElse("")).doesNotContain(BOB_KEY);
        }
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    @Test
    void aResultWhoseHeadIsNotTheBundleTipIsRejected() {
        podman.script = (spec, workspace, jobDir) -> {
            commitIn(workspace, Map.of("a.txt", "a"), "x", "jchaos", "jchaos@users.noreply.github.com");
            git(workspace, "bundle", "create", "--quiet", jobDir.resolve("result.bundle").toString(), originSha + "..HEAD");
            Files.writeString(jobDir.resolve("result.json"), authorResult("a".repeat(40)));
            return Exit.exited(0);
        };
        String id = launchAuthor();

        tick();

        assertThat(lastEvent(id, EventTypes.RESULT_REJECTED).detailJson().orElseThrow()).contains("HEAD_MISMATCH");
    }

    @Test
    void ciRetriggersLeftComesFromTheDaemonNotFromJobJson() {
        podman.script = (spec, workspace, jobDir) -> {
            // The agent edits job.json to give itself a retrigger, then claims CI_UNRELATED.
            Path jobJson = jobDir.resolve("job.json");
            Files.writeString(jobJson, Files.readString(jobJson).replace("\"ci_retriggers_left\":0", "\"ci_retriggers_left\":5"));
            Files.writeString(jobDir.resolve("result.json"), FIX_CI_UNRELATED);
            return Exit.exited(0);
        };
        String id = newJob(JobKind.FIX);
        supervisor.launch(fixRequest(id, 0));

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
    }

    // ---- review and fix keep the base the planner chose

    private LaunchRequest reviewRequest(String id, String baseSha) {
        JobInput input = JobInput.of(id, JobKind.REVIEW, BUG, job(id).attempt(), 2, 45, upstreamSha)
                .withBranch(BRANCH, baseSha)
                .withPr(originSha, 12)
                .withTestTargets(List.of("a.java"));
        return LaunchRequest.agent(input, new WorktreeBase.Detached(originSha));
    }

    private static String reviewResult(String headSha) {
        String head = headSha == null ? "" : "\"head_sha\":\"" + headSha + "\",";
        return """
                {"schema":"jchaos.result.v1","kind":"review","bug_id":"%s","outcome":"APPROVE",%s
                 "summary":"Looks right.","findings":[],"tests":{"status":"pass","targets":["a.java"]}}"""
                .formatted(BUG, head);
    }

    @Test
    void aReviewKeepsTheBaseTheDaemonPlannedAndRecordsItsHead() throws IOException {
        String planned = "e".repeat(40);
        String review = newJob(JobKind.REVIEW);
        supervisor.launch(reviewRequest(review, planned));

        assertThat(Files.readString(jobDir(review).resolve("job.json")))
                .contains("\"base_sha\":\"" + planned + "\"")
                .contains("\"head_sha\":\"" + originSha + "\"");
        String detail = lastEvent(review, EventTypes.JOB_STARTED).detailJson().orElseThrow();
        assertThat(detail).contains("\"base_sha\":\"" + planned + "\"").contains("\"head_sha\":\"" + originSha + "\"");
    }

    @Test
    void aReviewResultGetsTheHeadTheDaemonStartedItAt() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), reviewResult(null));
            return Exit.exited(0);
        };
        String id = newJob(JobKind.REVIEW);
        supervisor.launch(reviewRequest(id, originSha));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(JobContract.parseResult(job(id).resultJson().orElseThrow()).headSha()).contains(originSha);
    }

    @Test
    void aReviewResultThatNamesTheStartHeadIsKeptAsItIs() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), reviewResult(originSha));
            return Exit.exited(0);
        };
        String id = newJob(JobKind.REVIEW);
        supervisor.launch(reviewRequest(id, originSha));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(JobContract.parseResult(job(id).resultJson().orElseThrow()).headSha()).contains(originSha);
    }

    @Test
    void aReviewResultThatNamesAnotherHeadIsInvalid() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), reviewResult("d".repeat(40)));
            return Exit.exited(0);
        };
        String id = newJob(JobKind.REVIEW);
        supervisor.launch(reviewRequest(id, originSha));

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
    }

    // ---- ci-assess

    private static final int PR = 12;
    private static final long RUN = 987654321L;

    /** A queued {@code ci-assess} job for the PR head {@link #originSha} and run {@link #RUN}, with its evidence. */
    private String newCiAssess() throws IOException {
        return newCiAssess(RUN);
    }

    private String newCiAssess(long run) throws IOException {
        String id = "01HZ0000000000000000000" + String.format("%03d", ++seq);
        store.run(Durability.NORMAL, w -> w.insertJob(jchaos.store.CiAssessJob.newJob(
                id, BUG, new jchaos.store.CiAssessJob.Target(PR, originSha, run))));
        new CiEvidenceStore(config)
                .write(PR, originSha, run, new CiEvidence("failure log\n", "{\"run_id\":" + run + "}\n", "{\"jobs\":[]}\n"));
        return id;
    }

    private LaunchRequest ciAssessRequest(String id) {
        long run = jchaos.store.CiAssessJob.targetOf(job(id)).orElseThrow().runId();
        JobInput input = JobInput.of(id, JobKind.CI_ASSESS, BUG, job(id).attempt(), 2, 30, upstreamSha)
                .withBranch(BRANCH, originSha)
                .withPr(originSha, PR)
                .withCiRun(
                        run,
                        List.of(
                                new JobInput.Feedback("ci", "ci-failure.log"),
                                new JobInput.Feedback("ci", "ci-run.json"),
                                new JobInput.Feedback("ci", "ci-history.json")));
        Map<String, String> files = new CiEvidenceStore(config).launchFiles(PR, originSha, run).orElseThrow();
        return new LaunchRequest(input, new WorktreeBase.Detached(originSha), files, Optional.empty());
    }

    private static String ciAssessResult(String outcome, String verdict, String extra) {
        return """
                {"schema":"jchaos.result.v1","kind":"ci-assess","bug_id":"%s","outcome":"%s","confidence":"HIGH",
                 "summary":"Assessed.","failures":[{"job":"test (linux-x64, tier1)","verdict":"%s",
                 "category":"infrastructure","evidence":"Read timed out","note":"n"}]%s}"""
                .formatted(BUG, outcome, verdict, extra);
    }

    private String launchCiAssess() throws IOException {
        String id = newCiAssess();
        assertThat(supervisor.launch(ciAssessRequest(id))).isEqualTo(LaunchResult.STARTED);
        return id;
    }

    @Test
    void aCiAssessLaunchRecordsThePrHeadAndRunInTheJobStartedEvent() throws IOException {
        String id = launchCiAssess();

        String detail = lastEvent(id, EventTypes.JOB_STARTED).detailJson().orElseThrow();
        assertThat(detail)
                .contains("\"kind\":\"ci-assess\"")
                .contains("\"pr_number\":" + PR)
                .contains("\"head_sha\":\"" + originSha + "\"")
                .contains("\"ci_run_id\":" + RUN)
                .contains("\"base_sha\":\"" + originSha + "\"");
        assertThat(job(id).state()).isEqualTo(JobState.RUNNING);
    }

    @Test
    void aCiAssessJobHasAWorktreeAtThePrHeadNoCcacheAndNoBuildJobs() throws IOException {
        String id = launchCiAssess();

        assertThat(git(worktree(id), "rev-parse", "HEAD").strip()).isEqualTo(originSha);
        ContainerSpec spec = podman.runs.getFirst();
        assertThat(spec.mounts()).extracting(m -> m.containerPath()).doesNotContain("/workspace/ccache");
        assertThat(spec.mounts()).extracting(m -> m.hostPath().toString()).noneMatch(path -> path.contains("ci-evidence"));
        assertThat(spec.env())
                .containsEntry("JOB_KIND", "ci-assess")
                .containsEntry("BOB_MAX_TURNS", "80")
                .containsEntry("BOB_MAX_COST", "8.0");
        String jobJson = Files.readString(jobDir(id).resolve("job.json"));
        assertThat(JobContract.validateJob(jobJson)).isEmpty();
        assertThat(jobJson)
                .doesNotContain("build_jobs")
                .contains("\"ci_run_id\":" + RUN)
                .contains("\"pr_number\":" + PR);
        for (String name : List.of("ci-failure.log", "ci-run.json", "ci-history.json")) {
            assertThat(java.nio.file.attribute.PosixFilePermissions.toString(
                            Files.getPosixFilePermissions(jobDir(id).resolve(name))))
                    .isEqualTo("rw-------");
        }
        assertThat(jobDir(id).resolve("ci-failure.log")).hasContent("failure log\n");
    }

    @Test
    void everyOutcomeIsAcceptedAndRecordedWithoutABundle() throws IOException {
        long run = RUN;
        for (String[] row : new String[][] {
            {"UNRELATED", "unrelated"}, {"RELATED", "related"}, {"INCONCLUSIVE", "unknown"}
        }) {
            long thisRun = ++run;
            podman.script = (spec, workspace, jobDir) -> {
                Files.writeString(jobDir.resolve("result.json"), ciAssessResult(row[0], row[1], ""));
                return Exit.exited(0);
            };
            String id = newCiAssess(thisRun);
            assertThat(supervisor.launch(ciAssessRequest(id))).isEqualTo(LaunchResult.STARTED);

            tick();

            assertThat(job(id).state()).as(row[0]).isEqualTo(JobState.SUCCEEDED);
            assertThat(JobContract.parseResult(job(id).resultJson().orElseThrow()).outcome().name()).isEqualTo(row[0]);
            assertThat(intake.path(id)).doesNotExist();
            assertThat(eventTypes(id))
                    .containsSubsequence(
                            EventTypes.JOB_STARTED,
                            EventTypes.JOB_SUCCEEDED,
                            EventTypes.RESULT_ACCEPTED,
                            EventTypes.CI_ASSESSED);
            String detail = lastEvent(id, EventTypes.CI_ASSESSED).detailJson().orElseThrow();
            assertThat(detail)
                    .contains("\"head_sha\":\"" + originSha + "\"")
                    .contains("\"run_id\":" + thisRun)
                    .contains("\"pr_number\":" + PR)
                    .contains("\"outcome\":\"" + row[0] + "\"")
                    .contains("\"confidence\":\"HIGH\"")
                    .contains("\"failed_jobs\":[\"test (linux-x64, tier1)\"]");
        }
    }

    @Test
    void aJobJsonTheAgentRewroteCannotChangeTheHeadOrTheRunOfTheReap() throws IOException {
        String other = "d".repeat(40);
        podman.script = (spec, workspace, jobDir) -> {
            Path jobJson = jobDir.resolve("job.json");
            Files.writeString(
                    jobJson,
                    Files.readString(jobJson)
                            .replace(originSha, other)
                            .replace("\"ci_run_id\":" + RUN, "\"ci_run_id\":1")
                            .replace("\"pr_number\":" + PR, "\"pr_number\":99"));
            Files.writeString(jobDir.resolve("result.json"), ciAssessResult("UNRELATED", "unrelated", ""));
            return Exit.exited(0);
        };
        String id = launchCiAssess();

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        String detail = lastEvent(id, EventTypes.CI_ASSESSED).detailJson().orElseThrow();
        assertThat(detail)
                .contains("\"head_sha\":\"" + originSha + "\"")
                .contains("\"run_id\":" + RUN)
                .contains("\"pr_number\":" + PR)
                .doesNotContain(other);
    }

    @Test
    void aCiAssessResultThatClaimsAHeadIsInvalid() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(
                    jobDir.resolve("result.json"),
                    ciAssessResult("UNRELATED", "unrelated", ",\"head_sha\":\"" + originSha + "\""));
            return Exit.exited(0);
        };
        String id = launchCiAssess();

        tick();

        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(eventTypes(id)).doesNotContain(EventTypes.CI_ASSESSED);
    }

    @Test
    void anInvalidCiAssessResultIsRetriedAndThenTheAssessmentIsUnavailableWithoutTouchingTheCandidate()
            throws IOException {
        build(Map.of("jchaos.limits.max-attempts", "2"));
        store.run(Durability.NORMAL, w -> w.insertCandidate(new jchaos.store.NewCandidate(BUG, "title", upstreamSha)));
        var candidateBefore = store.candidate(BUG).orElseThrow();
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), "{\"schema\":\"jchaos.result.v1\"}");
            return Exit.exited(0);
        };
        String id = launchCiAssess();

        tick();

        // the first failure is retried: no verdict yet
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
        assertThat(eventTypes(id)).doesNotContain(EventTypes.CI_ASSESS_UNAVAILABLE, EventTypes.CI_ASSESSED);

        clock.advance(Duration.ofMinutes(6));
        assertThat(supervisor.launch(ciAssessRequest(id))).isEqualTo(LaunchResult.STARTED);
        assertThat(job(id).attempt()).isEqualTo(2);
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertThat(eventTypes(id)).doesNotContain(EventTypes.CI_ASSESSED);
        String detail = lastEvent(id, EventTypes.CI_ASSESS_UNAVAILABLE).detailJson().orElseThrow();
        assertThat(detail)
                .contains("\"head_sha\":\"" + originSha + "\"")
                .contains("\"run_id\":" + RUN)
                .contains("\"pr_number\":" + PR)
                .contains("\"failure_reason\":\"INVALID_RESULT");
        // never fails the candidate, and is not a fix attempt
        assertThat(store.candidate(BUG).orElseThrow()).isEqualTo(candidateBefore);
        assertThat(store.countJobs(BUG, JobKind.FIX)).isZero();
        assertThat(store.countJobs(BUG, JobKind.CI_ASSESS)).isEqualTo(1);
    }

    @Test
    void aCiAssessResultWithoutTheRecordedInputsIsInvalid() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), ciAssessResult("UNRELATED", "unrelated", ""));
            return Exit.exited(0);
        };
        String id = launchCiAssess();
        // the job_started event of the attempt is the only source of the head, run and PR: without it nothing is accepted
        store.run(Durability.FULL, w -> w.appendEvent(jchaos.store.NewEvent.of(EventTypes.JOB_STARTED)
                .bug(BUG)
                .job(id)
                .with("kind", "ci-assess")
                .with("attempt", 1)));

        tick();

        assertThat(eventTypes(id)).doesNotContain(EventTypes.CI_ASSESSED);
        assertThat(job(id).failureReason()).contains("INVALID_RESULT");
    }

    // ---- the daemon's own evidence files

    @Test
    void evidenceReplacesALinkThatTheAgentPlanted() throws IOException {
        Path victim = tmp.resolve("victim");
        Files.writeString(victim, "precious");
        podman.script = (spec, workspace, jobDir) -> {
            Files.createSymbolicLink(jobDir.resolve("inspect.json"), victim);
            Files.createSymbolicLink(jobDir.resolve("container-stderr.log"), victim);
            return Exit.exited(1);
        };
        String id = launchAuthor();

        tick();

        assertThat(victim).hasContent("precious");
        assertThat(Files.isSymbolicLink(jobDir(id).resolve("inspect.json"))).isFalse();
        assertThat(Files.isSymbolicLink(jobDir(id).resolve("container-stderr.log"))).isFalse();
    }

    @Test
    void aLinkedBobLogCannotBuyAFreeRetry() {
        Path forged = tmp.resolve("forged.jsonl");
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(forged, "{\"type\":\"error\",\"severity\":\"error\",\"message\":\"Invalid or expired API key.\"}\n");
            Files.createSymbolicLink(jobDir.resolve("bob.jsonl"), forged);
            return Exit.exited(1);
        };
        String id = launchAuthor();

        tick();

        assertThat(job(id).attempt()).isEqualTo(2);
        assertThat(job(id).failureReason()).contains("NON_ZERO_EXIT_1");
    }

    // ---- Bob outage

    /** Bob reports an outage as an {@code Error:} line on stderr (the container's), with no event in bob.jsonl. */
    private FakePodman.Script outage() {
        return (spec, workspace, jobDir) -> {
            podman.logs = "Error: Server Error. Bob's backend service is experiencing issues. Please try again.\n";
            return Exit.exited(1);
        };
    }

    @Test
    void aBobOutageConsumesNoAttemptAndPausesTheDispatcher() {
        podman.script = outage();
        String id = launchAuthor();

        tick();

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.QUEUED);
        assertThat(job.attempt()).isEqualTo(1);
        assertThat(job.notBefore()).isEmpty();
        assertThat(job.failureReason()).contains("BOB_UNAVAILABLE");
        assertThat(store.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL))
                .contains(clock.instant().plus(config.bob().outagePause()).toString());
        assertThat(store.syncState(SyncKeys.BOB_UNAVAILABLE_STREAK)).contains("1");
        assertThat(lastEvent(id, EventTypes.BOB_UNAVAILABLE).detailJson().orElseThrow()).contains("\"streak\":1");
        assertThat(store.eventsByType(EventTypes.PAUSED, 0, 10))
                .singleElement()
                .satisfies(e -> assertThat(e.detailJson().orElseThrow()).contains(
                        "\"source\":\"bob_outage\"",
                        "\"until\":\"" + clock.instant().plus(config.bob().outagePause()) + "\""));
        assertThat(worktree(id)).doesNotExist();
    }

    @Test
    void repeatedBobOutagesDoNotConsumeAttemptsAndGrowStreak() {
        podman.script = outage();
        String id = launchAuthor();
        for (int i = 1; i <= 4; i++) {
            tick();
            assertThat(job(id).attempt()).isEqualTo(1);
            assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
            assertThat(store.syncState(SyncKeys.BOB_UNAVAILABLE_STREAK)).contains(Integer.toString(i));
            assertThat(supervisor.launch(authorRequest(id))).isEqualTo(LaunchResult.STARTED);
        }
        // the later failures extend the running pause: one paused event for the outage
        assertThat(store.eventsByType(EventTypes.PAUSED, 0, 10)).hasSize(1);
    }

    @Test
    void aSuccessEndsTheOutageStreak() {
        podman.script = outage();
        String id = launchAuthor();
        tick();
        assertThat(store.syncState(SyncKeys.BOB_UNAVAILABLE_STREAK)).contains("1");

        podman.script = commits(Map.of("src/Fix.java", "class Fix {}\n"), "8212345: fix");
        supervisor.launch(authorRequest(id));
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(store.syncState(SyncKeys.BOB_UNAVAILABLE_STREAK)).isEmpty();
    }

    // ---- attempts, backoff, retention

    @Test
    void theBackoffGrowsAndTheLastDelayRepeats() {
        build(Map.of("jchaos.limits.max-attempts", "5"));
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = newJob(JobKind.AUTHOR);
        List<Duration> delays = new java.util.ArrayList<>();
        for (int attempt = 1; attempt <= 4; attempt++) {
            clock.advance(Duration.ofHours(4));
            assertThat(supervisor.launch(authorRequest(id))).isEqualTo(LaunchResult.STARTED);
            tick();
            Job job = job(id);
            assertThat(job.attempt()).isEqualTo(attempt + 1);
            delays.add(Duration.between(clock.instant(), job.notBefore().orElseThrow()));
        }

        assertThat(delays)
                .containsExactly(Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(3), Duration.ofHours(3));
    }

    @Test
    void aRetryStartsFromAFreshWorkspace() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(workspace.resolve("leftover.txt"), "x");
            return Exit.exited(1);
        };
        String id = launchAuthor();
        tick();
        assertThat(worktree(id)).doesNotExist();

        clock.advance(Duration.ofMinutes(6));
        podman.script = (spec, workspace, jobDir) -> {
            assertThat(workspace.resolve("leftover.txt")).doesNotExist();
            return Exit.RUNNING;
        };
        assertThat(supervisor.launch(authorRequest(id))).isEqualTo(LaunchResult.STARTED);
        assertThat(job(id).attempt()).isEqualTo(2);
    }

    @Test
    void whenAttemptsRunOutTheJobFailsAndKeepsItsWorkspaceForDiagnosis() {
        build(Map.of("jchaos.limits.max-attempts", "2"));
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = launchAuthor();
        tick();
        clock.advance(Duration.ofMinutes(6));
        supervisor.launch(authorRequest(id));
        tick();

        Job job = job(id);
        assertThat(job.state()).isEqualTo(JobState.FAILED);
        assertThat(job.attempt()).isEqualTo(2);
        assertThat(job.finishedAt()).contains(clock.instant());
        assertThat(job.worktreePath()).contains(worktree(id).toString());
        assertThat(worktree(id)).exists();
        assertThat(jobDir(id).resolve("container-stderr.log")).exists();
        assertThat(lastEvent(id, EventTypes.JOB_FAILED).detailJson().orElseThrow()).contains("\"will_retry\":false");
    }

    // ---- exhausted attempts and the candidate (P4-01)

    private void candidateIn(CandidateStatus status) {
        store.run(Durability.NORMAL, w -> {
            w.insertCandidate(new jchaos.store.NewCandidate(BUG, "title", upstreamSha));
            w.updateCandidate(BUG, Optional.empty(), CandidatePatch.status(status));
        });
    }

    private void assertCandidateFailed(String jobId, CandidateStatus from) {
        Candidate candidate = store.candidate(BUG).orElseThrow();
        assertThat(candidate.status()).isEqualTo(CandidateStatus.FAILED);
        assertThat(candidate.failureReason()).isPresent();
        assertThat(candidate.failureReason()).isEqualTo(job(jobId).failureReason());
        String detail = lastEvent(jobId, EventTypes.STATUS_CHANGED).detailJson().orElseThrow();
        assertThat(detail)
                .contains("\"from\":\"" + from.wire() + "\"")
                .contains("\"to\":\"failed\"")
                .contains("\"reason\":\"" + candidate.failureReason().orElseThrow() + "\"");
    }

    @Test
    void anAuthorThatRunsOutOfAttemptsFailsItsCandidate() {
        build(Map.of("jchaos.limits.max-attempts", "2"));
        candidateIn(CandidateStatus.AUTHORING);
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = launchAuthor();
        tick();

        // a retry leaves the candidate alone
        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(store.candidate(BUG).orElseThrow().status()).isEqualTo(CandidateStatus.AUTHORING);
        assertThat(eventTypes(id)).doesNotContain(EventTypes.STATUS_CHANGED);

        clock.advance(Duration.ofMinutes(6));
        supervisor.launch(authorRequest(id));
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertCandidateFailed(id, CandidateStatus.AUTHORING);
    }

    @Test
    void aTriageThatRunsOutOfAttemptsFailsItsCandidate() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        candidateIn(CandidateStatus.DISCOVERED);
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = newJob(JobKind.TRIAGE);
        assertThat(supervisor.launch(triageRequest(id))).isEqualTo(LaunchResult.STARTED);
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertCandidateFailed(id, CandidateStatus.DISCOVERED);
    }

    @Test
    void aFixThatRunsOutOfAttemptsFailsItsCandidate() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        candidateIn(CandidateStatus.FIXING);
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = newJob(JobKind.FIX);
        assertThat(supervisor.launch(fixRequest(id, 1))).isEqualTo(LaunchResult.STARTED);
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertCandidateFailed(id, CandidateStatus.FIXING);
    }

    @Test
    void aReviewThatRunsOutOfAttemptsLeavesItsCandidateAsItIs() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        candidateIn(CandidateStatus.REVIEWING);
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = newJob(JobKind.REVIEW);
        assertThat(supervisor.launch(reviewRequest(id, originSha))).isEqualTo(LaunchResult.STARTED);
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertThat(store.candidate(BUG).orElseThrow().status()).isEqualTo(CandidateStatus.REVIEWING);
        assertThat(eventTypes(id)).doesNotContain(EventTypes.STATUS_CHANGED);
    }

    @Test
    void anExhaustedJobDoesNotTouchACandidateThatIsAlreadyTerminal() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        candidateIn(CandidateStatus.CLOSED);
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = launchAuthor();
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        assertThat(store.candidate(BUG).orElseThrow().status()).isEqualTo(CandidateStatus.CLOSED);
        assertThat(eventTypes(id)).doesNotContain(EventTypes.STATUS_CHANGED);
    }

    @Test
    void aFailedJobIsSweptAfterTheRetentionWindow() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = launchAuthor();
        tick();
        assertThat(job(id).state()).isEqualTo(JobState.FAILED);

        clock.advance(Duration.ofDays(2));
        tick();
        assertThat(worktree(id)).exists();

        clock.advance(Duration.ofDays(2));
        tick();

        assertThat(worktree(id)).doesNotExist();
        assertThat(jobDir(id)).doesNotExist();
        assertThat(job(id).worktreePath()).isEmpty();
        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
    }

    @Test
    void aSucceededJobKeepsItsJobDirectoryForTheLogRetentionWindow() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), TRIAGE_ACCEPT);
            return Exit.exited(0);
        };
        String id = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(id));
        tick();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(jobDir(id).resolve("result.json")).exists();

        clock.advance(Duration.ofDays(13));
        tick();
        assertThat(jobDir(id)).exists();

        clock.advance(Duration.ofDays(2));
        tick();

        assertThat(jobDir(id)).doesNotExist();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        assertThat(job(id).resultJson()).isPresent();
    }

    @Test
    void anIntakeRefGoesWithTheJobDirectoryOfASucceededAuthor() {
        podman.script = commits(Map.of("src/Fix.java", "class Fix {}\n"), "8212345: fix");
        String id = launchAuthor();
        tick();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        String head = mirror.resolve(IntakeRepository.mirrorRef(id)).orElseThrow();

        clock.advance(Duration.ofDays(13));
        tick();
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).contains(head);
        assertThat(jobDir(id)).exists();

        clock.advance(Duration.ofDays(2));
        tick();

        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
        assertThat(jobDir(id)).doesNotExist();
        assertThat(mirror.exists(head)).as("the objects stay until the disk guard's gc").isTrue();
        tick(); // nothing left to do, and no error
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
    }

    @Test
    void theRetentionSweepsRunAtMostOncePerJobSweepInterval() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = launchAuthor();
        tick();
        assertThat(job(id).state()).isEqualTo(JobState.FAILED);

        clock.advance(Duration.ofDays(3).minusSeconds(5));
        tick(); // a sweep, the job is five seconds short of its retention
        assertThat(worktree(id)).exists();

        clock.advance(Duration.ofSeconds(10));
        tick(); // the job is past its retention now, but the last sweep was 10 seconds ago
        assertThat(worktree(id)).exists();
        assertThat(job(id).worktreePath()).isPresent();

        clock.advance(ContainerSupervisor.JOB_SWEEP_EVERY);
        tick();
        assertThat(worktree(id)).doesNotExist();
        assertThat(job(id).worktreePath()).isEmpty();
    }

    @Test
    void aSweptSucceededJobIsMarkedAndNeverVisitedAgain() throws IOException {
        String id = succeededTriage();
        Instant pastRetention = clock.instant().plus(Duration.ofDays(15));
        assertThat(store.succeededJobsToSweep(pastRetention)).extracting(FinishedJob::jobId).containsExactly(id);

        clock.advance(Duration.ofDays(15));
        tick();

        assertThat(jobDir(id)).doesNotExist();
        assertThat(store.succeededJobsToSweep(pastRetention.plus(Duration.ofDays(1)))).isEmpty();

        // a directory that reappears is not touched: the marked job is not visited any more
        Files.createDirectories(jobDir(id));
        clock.advance(ContainerSupervisor.JOB_SWEEP_EVERY);
        tick();
        assertThat(jobDir(id)).exists();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
    }

    @Test
    void aSucceededJobWhoseDirectoryIsAlreadyGoneIsMarkedSwept() throws IOException {
        String id = succeededTriage();
        SafeDelete.deleteTree(home, jobDir(id));
        Instant pastRetention = clock.instant().plus(Duration.ofDays(15));

        clock.advance(Duration.ofDays(15));
        tick();

        assertThat(store.succeededJobsToSweep(pastRetention.plus(Duration.ofDays(1)))).isEmpty();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
    }

    @Test
    void aFailureWhileRemovingTheJobDirectoryLeavesTheSucceededJobUnmarked() throws IOException {
        String id = succeededTriage();
        // the job directory itself cannot be unlinked from a read-only parent (SafeDelete only repairs what is inside it)
        Path jobs = home.resolve("jobs");
        Files.setPosixFilePermissions(jobs, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        Instant pastRetention = clock.instant().plus(Duration.ofDays(15));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(
                    Files.isWritable(jobs), "the permission bits do not bind this user");
            clock.advance(Duration.ofDays(15));
            tick();
            assertThat(jobDir(id)).exists();
            assertThat(store.succeededJobsToSweep(pastRetention.plus(Duration.ofDays(1)))).hasSize(1);
        } finally {
            Files.setPosixFilePermissions(jobs, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }

        clock.advance(ContainerSupervisor.JOB_SWEEP_EVERY);
        tick();

        assertThat(jobDir(id)).doesNotExist();
        assertThat(store.succeededJobsToSweep(pastRetention.plus(Duration.ofDays(2)))).isEmpty();
    }

    private String succeededTriage() throws IOException {
        podman.script = (spec, workspace, jobDir) -> {
            Files.writeString(jobDir.resolve("result.json"), TRIAGE_ACCEPT);
            return Exit.exited(0);
        };
        String id = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(id));
        tick();
        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
        return id;
    }

    @Test
    void aFailedJobsSweepDropsAStaleIntakeRef() {
        build(Map.of("jchaos.limits.max-attempts", "1"));
        podman.script = (spec, workspace, jobDir) -> Exit.exited(1);
        String id = launchAuthor();
        tick();
        assertThat(job(id).state()).isEqualTo(JobState.FAILED);
        plantIntakeRef(id);

        clock.advance(Duration.ofDays(2));
        tick();
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isPresent();

        clock.advance(Duration.ofDays(2));
        tick();

        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
        assertThat(worktree(id)).doesNotExist();
    }

    @Test
    void aRequeuedJobDropsTheStaleIntakeRefOfAnInterruptedReap() {
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = launchAuthor();
        plantIntakeRef(id);
        podman.forget("jchaos-" + id);

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(id))).isEmpty();
    }

    /** The leftover of a reap that fetched into the mirror and then did not finish. */
    private void plantIntakeRef(String jobId) {
        git(home.resolve("mirror.git"), "update-ref", IntakeRepository.mirrorRef(jobId), upstreamSha);
        assertThat(mirror.resolve(IntakeRepository.mirrorRef(jobId))).contains(upstreamSha);
    }

    // ---- robustness

    @Test
    void aFailureWhileHarvestingLeavesTheJobRunningForTheNextTick() throws IOException {
        podman.script = commits(Map.of("src/Fix.java", "class Fix {}\n"), "8212345: fix");
        String id = launchAuthor();
        Files.writeString(home.resolve("intake"), "in the way");

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.RUNNING);

        Files.delete(home.resolve("intake"));
        tick();

        assertThat(job(id).state()).isEqualTo(JobState.SUCCEEDED);
    }

    @Test
    void oneJobsFailureDoesNotStopTheOthers() throws IOException {
        podman.script = commits(Map.of("src/Fix.java", "class Fix {}\n"), "8212345: fix");
        String author = launchAuthor();
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String triage = newJob(JobKind.TRIAGE);
        supervisor.launch(triageRequest(triage));
        Files.writeString(home.resolve("intake"), "in the way");

        clock.advance(Duration.ofSeconds(10));
        tick();

        assertThat(job(author).state()).isEqualTo(JobState.RUNNING);
        assertThat(job(triage).leaseUntil()).contains(clock.instant().plus(Duration.ofSeconds(30)));
    }

    @Test
    void anInterruptedJobIsRequeuedWithItsAttemptAndAFreshWorkspace() {
        podman.script = (spec, workspace, jobDir) -> Exit.RUNNING;
        String id = launchAuthor();
        store.run(Durability.FULL, w -> w.transitionJob(id, JobState.RUNNING, JobPatch.to(JobState.INTERRUPTED)));

        tick();

        assertThat(job(id).state()).isEqualTo(JobState.QUEUED);
        assertThat(job(id).attempt()).isEqualTo(1);
        assertThat(worktree(id)).doesNotExist();
        assertThat(jobDir(id)).doesNotExist();
        assertThat(podman.exists("jchaos-" + id)).isFalse();
        assertThat(store.jobsByState(Set.of(JobState.QUEUED))).hasSize(1);
    }
}
