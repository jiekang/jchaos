package jchaos.supervisor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import jchaos.config.JchaosConfig;
import jchaos.config.PrivateFiles;
import jchaos.config.Secrets;
import jchaos.git.GitIdentity;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorManager;
import jchaos.git.Mount;
import jchaos.git.SafeDelete;
import jchaos.git.Worktree;
import jchaos.github.GitHubCredentials;
import jchaos.github.PatCredentials;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.podman.ContainerSpec;
import jchaos.podman.ContainerState;
import jchaos.podman.PodmanClient;
import jchaos.result.JobContract;
import jchaos.result.JobInput;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.result.ResultChecker;
import jchaos.result.ResultContext;
import jchaos.result.UpstreamCommits;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.FinishedJob;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.StateWriter;
import jchaos.store.SyncKeys;
import jchaos.supervisor.classify.BobOutcomeClassifier;
import jchaos.supervisor.classify.Classification;
import jchaos.supervisor.classify.Facts;
import jchaos.supervisor.classify.ResultState;
import org.jboss.logging.Logger;

/**
 * Starts the job containers and reaps them (architecture 7.2, 7.5, 3.4.5). {@link #launch} turns a {@code QUEUED} job
 * into a {@code RUNNING} one with a running container, and {@link #tick} is the supervisor loop: it renews leases,
 * enforces the wall-clock timeout, reaps finished containers, requeues {@code LOST} and {@code INTERRUPTED} jobs and
 * sweeps the workspaces of old {@code FAILED} jobs and the job directories of old {@code SUCCEEDED} ones (the two
 * retention sweeps run at most every {@link #JOB_SWEEP_EVERY}, not on every tick).
 *
 * <p><b>Trust.</b> Everything under {@code jobs/<job_id>/} and the workspace belongs to the agent. The daemon reads those
 * files only through {@link UntrustedFiles}, takes the commit it checks a bundle against ({@code base_sha}) and
 * {@code ci_retriggers_left} (and for a {@code ci-assess} job {@code pr_number}, {@code head_sha} and {@code ci_run_id})
 * from its own {@code job_started} event and never from {@code job.json} or {@code result.json}, and writes its own evidence ({@code container-stderr.log}, {@code inspect.json}) by replacing the file.
 *
 * <p><b>Order of a launch.</b> The {@code QUEUED -> RUNNING} transition (with the lease and the {@code job_started}
 * event) is committed with full durability <em>before</em> the container exists, so a crash in between leaves a
 * {@code RUNNING} job without a container, which the first tick after its lease expired turns into {@code LOST}. A
 * container that exists with no {@code RUNNING} job is the recovery pass's business.
 *
 * <p>Methods are {@code synchronized}: one launch or tick at a time. A tick runs every job under its own try-block, so
 * one job's failure (a mirror or git error while harvesting, say) leaves that job {@code RUNNING} for the next tick and
 * does not stop the others.
 */
@ApplicationScoped
public class ContainerSupervisor {

    private static final Logger LOG = Logger.getLogger(ContainerSupervisor.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    /** The kinds whose exhausted attempts make the candidate {@code failed}; {@code review} and {@code ci-assess} do not. */
    private static final Set<JobKind> FAILS_CANDIDATE_WHEN_EXHAUSTED = Set.of(JobKind.TRIAGE, JobKind.AUTHOR, JobKind.FIX);

    /** The container name of a job. */
    public static String containerName(String jobId) {
        return "jchaos-" + jobId;
    }

    /** The lease of a running job is this many supervisor intervals long (a lease is renewed by every tick). */
    static final int LEASE_TICKS = 6;

    static final int MAX_RESULT_BYTES = 1 << 20;
    static final int BOB_JSONL_WINDOW = 64 << 10;
    static final int BOB_JSONL_LINES = 20;
    static final int STDERR_WINDOW = 8 << 10;
    /** How many events of a bug are searched for the events of one job. */
    static final int EVENT_SCAN = 1000;
    static final int MAX_PROBLEMS_IN_EVENT = 5;
    /** The {@code job_started} detail keys: the inputs the daemon trusts when it reaps. */
    static final String BASE_SHA = "base_sha";
    static final String HEAD_SHA = "head_sha";
    /** The identity ({@code name}, {@code email}) every commit of the job's bundle must carry, checked at intake. */
    static final String GIT_IDENTITY = "git_identity";
    static final String CI_RETRIGGERS_LEFT = "ci_retriggers_left";
    /** The extra {@code job_started} keys of a {@code ci-assess} job: with {@link #HEAD_SHA}, the inputs of waiver condition W1. */
    static final String PR_NUMBER = "pr_number";
    static final String CI_RUN_ID = "ci_run_id";

    /** How often the CI evidence retention sweep asks GitHub about the PRs that have evidence. */
    static final Duration CI_EVIDENCE_SWEEP_EVERY = Duration.ofMinutes(5);

    /**
     * How often the retention sweeps of the {@code FAILED} and {@code SUCCEEDED} jobs run. Lease renewal and reaping
     * need the supervisor interval, the retention sweeps (which act on jobs that finished days ago) do not.
     */
    static final Duration JOB_SWEEP_EVERY = Duration.ofMinutes(1);

    /** How often {@link #drain} looks at the running containers while it waits. */
    private static final long DRAIN_POLL_NANOS = Duration.ofSeconds(1).toNanos();

    private final StateStore store;
    private final MirrorManager mirror;
    private final PodmanClient podman;
    private final IntakeRepository intake;
    private final JchaosConfig config;
    private final Secrets secrets;
    private final GitHubCredentials credentials;
    private final Clock clock;
    /** The retention sweep of the daemon-private CI evidence, absent where nothing assesses CI failures. */
    private final CiEvidenceSweep ciEvidenceSweep;
    private Instant lastCiEvidenceSweep = Instant.MIN;
    private Instant lastJobSweep = Instant.MIN;

    /** Set by {@link #drain}: no job is launched any more. Cleared by {@link #recover}. */
    private volatile boolean draining;

    public ContainerSupervisor(
            StateStore store,
            MirrorManager mirror,
            PodmanClient podman,
            IntakeRepository intake,
            JchaosConfig config,
            Secrets secrets,
            Clock clock) {
        this(store, mirror, podman, intake, config, secrets, clock, null);
    }

    public ContainerSupervisor(
            StateStore store,
            MirrorManager mirror,
            PodmanClient podman,
            IntakeRepository intake,
            JchaosConfig config,
            Secrets secrets,
            Clock clock,
            CiEvidenceSweep ciEvidenceSweep) {
        this(store, mirror, podman, intake, config, secrets, new PatCredentials(secrets), clock, ciEvidenceSweep);
    }

    @Inject
    public ContainerSupervisor(
            StateStore store,
            MirrorManager mirror,
            PodmanClient podman,
            IntakeRepository intake,
            JchaosConfig config,
            Secrets secrets,
            GitHubCredentials credentials,
            Clock clock,
            CiEvidenceSweep ciEvidenceSweep) {
        this.ciEvidenceSweep = ciEvidenceSweep;
        this.store = store;
        this.mirror = mirror;
        this.podman = podman;
        this.intake = intake;
        this.config = config;
        this.secrets = secrets;
        this.credentials = credentials;
        this.clock = clock;
    }

    private List<String> secretValues() {
        List<String> values = new ArrayList<>(credentials.secretValues());
        values.add(secrets.bobApiKey());
        return values;
    }

    // ---- launching

    /**
     * Provisions the workspace and the job directory, moves the job to {@code RUNNING} and starts its container.
     *
     * @throws IllegalArgumentException if {@code request} does not match the job row, or the {@code job.json} it
     *                                  describes is not valid (a dispatcher fault; the job stays {@code QUEUED})
     * @throws RuntimeException         if the mirror or the file system fails before the transition: the job stays
     *                                  {@code QUEUED} and the dispatcher tries again
     */
    public synchronized LaunchResult launch(LaunchRequest request) {
        if (draining) {
            LOG.debugf("supervisor: job %s not launched, the daemon is draining", request.input().jobId());
            return LaunchResult.NOT_QUEUED;
        }
        JobInput input = request.input();
        Job job = store.job(input.jobId()).orElseThrow(() -> new IllegalArgumentException("unknown job"));
        if (job.kind() != input.kind() || !job.bugId().equals(input.bugId())) {
            throw new IllegalArgumentException("the request does not match the job");
        }
        Instant now = clock.instant();
        if (job.state() != JobState.QUEUED
                || job.attempt() != input.attempt()
                || job.notBefore().filter(now::isBefore).isPresent()) {
            LOG.debugf("supervisor: job %s not launched: state %s, attempt %d (request attempt %d), not before %s",
                    job.jobId(), job.state(), job.attempt(), input.attempt(), job.notBefore().map(Instant::toString).orElse("none"));
            return LaunchResult.NOT_QUEUED;
        }
        validateFeedback(request);

        LOG.debugf("supervisor: launching job %s (%s) of %s, attempt %d", job.jobId(), job.kind().wire(), job.bugId(), job.attempt());
        Worktree worktree = mirror.createWorktree(job.jobId(), request.base());
        try {
            intake.delete(job.jobId());
            Path jobDirectory = freshJobDirectory(job.jobId());
            JobInput written = withDaemonBase(input, worktree);
            writeJobFiles(jobDirectory, written, request);
            ContainerSpec spec = specOf(job, written, worktree, jobDirectory, request);

            Instant lease = now.plus(leaseLength());
            boolean moved = store.write(Durability.FULL, writer -> {
                JobPatch patch = JobPatch.to(JobState.RUNNING)
                        .setStartedAt(now)
                        .setLeaseUntil(lease)
                        .setWorktreePath(worktree.path().toString())
                        .clearContainerId()
                        .clearNotBefore();
                if (!writer.transitionJob(job.jobId(), JobState.QUEUED, patch)) {
                    return false;
                }
                NewEvent started = NewEvent.of(EventTypes.JOB_STARTED)
                        .bug(job.bugId())
                        .job(job.jobId())
                        .with("kind", job.kind().wire())
                        .with("attempt", job.attempt())
                        .with(BASE_SHA, written.baseSha().orElse(worktree.baseSha()))
                        .with(GIT_IDENTITY, identityDetail(written.effectiveGitIdentity()));
                if (written.headSha().isPresent()) {
                    started = started.with(HEAD_SHA, written.headSha().get());
                }
                if (written.ciRetriggersLeft().isPresent()) {
                    started = started.with(CI_RETRIGGERS_LEFT, written.ciRetriggersLeft().getAsInt());
                }
                if (job.kind() == JobKind.CI_ASSESS) {
                    // The trusted inputs of the reap and of waiver condition W1: written here, in the same FULL
                    // transaction as the state change, and read back from this event, never from job.json.
                    started = started
                            .with(PR_NUMBER, written.prNumber().getAsInt())
                            .with(CI_RUN_ID, written.ciRunId().getAsLong());
                }
                writer.appendEvent(started);
                writer.countJobStarted(LocalDate.ofInstant(now, ZoneOffset.UTC));
                return true;
            });
            if (!moved) {
                LOG.debugf("supervisor: job %s was no longer queued at the transition to running", job.jobId());
                removeWorkspaces(job.jobId());
                return LaunchResult.NOT_QUEUED;
            }
            return startContainer(job, spec);
        } catch (IOException e) {
            removeQuietly(job.jobId());
            throw new UncheckedIOException("cannot prepare the job directory", e);
        } catch (RuntimeException e) {
            removeQuietly(job.jobId());
            throw e;
        }
    }

    private LaunchResult startContainer(Job job, ContainerSpec spec) {
        String containerId;
        try {
            containerId = podman.run(spec);
        } catch (RuntimeException e) {
            LOG.warnf("podman could not start the container of job %s: %s", job.jobId(), e.getClass().getSimpleName());
            removeContainerQuietly(spec.name());
            markLost(job, "START_FAILED");
            removeQuietly(job.jobId());
            return LaunchResult.START_FAILED;
        }
        store.run(Durability.NORMAL, writer -> writer.transitionJob(
                job.jobId(), JobState.RUNNING, JobPatch.to(JobState.RUNNING).setContainerId(containerId)));
        LOG.debugf("supervisor: job %s is running in container %s", job.jobId(), spec.name());
        return LaunchResult.STARTED;
    }

    private void validateFeedback(LaunchRequest request) {
        request.input().feedback().ifPresent(items -> {
            for (JobInput.Feedback item : items) {
                if (!request.files().containsKey(item.file())) {
                    throw new IllegalArgumentException("job.json names a feedback file that the request does not hold");
                }
            }
        });
    }

    /**
     * For an {@code author} job, {@code base_sha} of {@code job.json} is the commit the workspace really starts at: the
     * mirror was fetched just before, so the tip the dispatcher saw may have moved, and the bundle is checked against
     * the start commit. The base of a {@code review} (the {@code master} tip the diff is taken against) and of a
     * {@code fix} (the PR head, or the {@code master} tip to merge in conflict mode) is a decision of the planner and
     * stays as planned.
     */
    private static JobInput withDaemonBase(JobInput input, Worktree worktree) {
        if (input.kind() == JobKind.AUTHOR && input.baseSha().isPresent() && input.branch().isPresent()) {
            return input.withBranch(input.branch().get(), worktree.baseSha());
        }
        return input;
    }

    private Path freshJobDirectory(String jobId) throws IOException {
        Path directory = jobDirectory(jobId);
        SafeDelete.deleteTree(config.home(), directory);
        PrivateFiles.createDirectories(directory);
        return directory;
    }

    private void writeJobFiles(Path jobDirectory, JobInput input, LaunchRequest request) throws IOException {
        if (input.kind().usesAgent()) {
            String json = input.toJson();
            List<String> problems = JobContract.validateJob(json);
            if (!problems.isEmpty()) {
                throw new IllegalArgumentException("job.json is not valid: " + problems);
            }
            UntrustedFiles.replace(jobDirectory.resolve("job.json"), json.getBytes(StandardCharsets.UTF_8));
        }
        for (Map.Entry<String, String> file : request.files().entrySet()) {
            UntrustedFiles.replace(jobDirectory.resolve(file.getKey()), file.getValue().getBytes(StandardCharsets.UTF_8));
        }
    }

    private ContainerSpec specOf(
            Job job, JobInput input, Worktree worktree, Path jobDirectory, LaunchRequest request) throws IOException {
        JobKind kind = job.kind();
        List<Mount> mounts = new ArrayList<>(worktree.mounts());
        mounts.add(new Mount(jobDirectory, "/workspace/job", false));
        if (kind == JobKind.AUTHOR || kind == JobKind.REVIEW || kind == JobKind.FIX) {
            Path ccache = config.home().resolve("ccache");
            PrivateFiles.createDirectories(ccache);
            mounts.add(new Mount(ccache, "/workspace/ccache", false));
        }
        Map<String, String> env = new LinkedHashMap<>();
        env.put("JOB_KIND", kind.wire());
        env.put("JOBS", Integer.toString(input.buildJobs()));
        if (kind.usesAgent()) {
            env.put("BOB_MAX_TURNS", Integer.toString(JchaosConfig.maxTurnsOf(config.bob().maxTurns(), kind)));
            env.put("BOB_MAX_COST", BigDecimal.valueOf(JchaosConfig.maxCostOf(config.bob().maxCost(), kind)).toPlainString());
            env.put("HTTPS_PROXY", config.proxy().url());
            env.put("https_proxy", config.proxy().url());
        }
        request.release().ifPresent(release -> {
            env.put("RELEASE_VERSION", release.version());
            env.put("RELEASE_DATE", release.date());
        });
        return new ContainerSpec(
                containerName(job.jobId()),
                PodmanClient.agentImage(config.image().tag()),
                job.jobId(),
                job.bugId(),
                kind,
                mounts,
                env,
                kind.usesAgent() ? Optional.of(config.network().name()) : Optional.empty(),
                kind.usesAgent(),
                input.buildJobs(),
                config.limits().memoryGb(),
                config.limits().pids());
    }

    // ---- graceful shutdown (architecture 3.3 step 4)

    /**
     * What {@link #drain} did.
     *
     * @param finished    the jobs that were {@code RUNNING} when the drain began and are not any more, because their
     *                    container ended within the grace period (or the job was lost)
     * @param interrupted the jobs whose container was killed at the end of the grace period: now {@code INTERRUPTED}
     */
    public record Drained(int finished, int interrupted) {}

    /**
     * The graceful shutdown: no job is launched from now on, the running containers get {@code grace} to finish (the
     * supervisor tick keeps reaping them, so a result that arrives in time is processed as usual), and the containers
     * that are still running afterwards are killed and removed. Their jobs become {@code INTERRUPTED} with a
     * {@code job_interrupted} event and keep their attempt number: the next start requeues them without consuming an
     * attempt. The caller has paused the scheduler, so nothing else ticks meanwhile.
     */
    public Drained drain(Duration grace) {
        draining = true;
        int before = store.jobsByState(Set.of(JobState.RUNNING)).size();
        LOG.debugf("shutdown: draining, %d running job(s), grace period %s", before, grace);
        long deadline = System.nanoTime() + grace.toNanos();
        while (true) {
            try {
                tick();
            } catch (RuntimeException e) {
                LOG.warnf("shutdown: supervisor tick failed: %s", e.getClass().getSimpleName());
            }
            if (store.jobsByState(Set.of(JobState.RUNNING)).isEmpty()) {
                break;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                break;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(remaining, DRAIN_POLL_NANOS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return interruptRunning(before);
    }

    private synchronized Drained interruptRunning(int before) {
        int interrupted = 0;
        for (Job job : store.jobsByState(Set.of(JobState.RUNNING))) {
            try {
                interrupt(job);
                interrupted++;
            } catch (RuntimeException e) {
                LOG.warnf("shutdown: job %s: %s", job.jobId(), e.getClass().getSimpleName());
            }
        }
        return new Drained(Math.max(0, before - interrupted), interrupted);
    }

    private void interrupt(Job job) {
        String name = containerName(job.jobId());
        LOG.debugf("shutdown: interrupting job %s (container %s)", job.jobId(), name);
        try {
            podman.kill(name);
        } catch (RuntimeException e) {
            LOG.warnf("shutdown: cannot kill container %s: %s", name, e.getClass().getSimpleName());
        }
        removeContainerQuietly(name);
        store.run(Durability.FULL, writer -> {
            if (writer.transitionJob(
                    job.jobId(),
                    JobState.RUNNING,
                    JobPatch.to(JobState.INTERRUPTED).clearContainerId().clearLeaseUntil())) {
                writer.appendEvent(NewEvent.of(EventTypes.JOB_INTERRUPTED)
                        .bug(job.bugId())
                        .job(job.jobId())
                        .with("kind", job.kind().wire())
                        .with("attempt", job.attempt())
                        .with("reason", "shutdown"));
            }
        });
    }

    // ---- the supervisor loop

    /** One pass of the supervisor loop (architecture 7.5.2). Never throws for a single job's failure. */
    public synchronized void tick() {
        Instant now = clock.instant();
        List<Job> running = store.jobsByState(Set.of(JobState.RUNNING));
        LOG.debugf("supervisor: tick, %d running job(s)", running.size());
        for (Job job : running) {
            guarded(job, () -> superviseRunning(job, now));
        }
        for (Job job : store.jobsByState(Set.of(JobState.LOST, JobState.INTERRUPTED))) {
            guarded(job, () -> requeue(job));
        }
        sweepFinishedJobs(now);
        sweepCiEvidence(now);
    }

    /**
     * The retention sweeps of the {@code FAILED} and {@code SUCCEEDED} jobs, at most every {@link #JOB_SWEEP_EVERY}.
     * The store returns only the jobs past their retention that still have something to sweep.
     */
    private void sweepFinishedJobs(Instant now) {
        if (lastJobSweep.plus(JOB_SWEEP_EVERY).isAfter(now)) {
            return;
        }
        lastJobSweep = now;
        for (FinishedJob job : store.failedJobsToSweep(now.minus(config.retention().failedWorktree()))) {
            guarded(job.jobId(), JobState.FAILED, () -> sweepFailed(job));
        }
        for (FinishedJob job : store.succeededJobsToSweep(now.minus(config.retention().jobLogs()))) {
            guarded(job.jobId(), JobState.SUCCEEDED, () -> sweepSucceeded(job, now));
        }
    }

    /** The retention sweep of the CI evidence copies, at most every {@link #CI_EVIDENCE_SWEEP_EVERY}. */
    private void sweepCiEvidence(Instant now) {
        if (ciEvidenceSweep == null || lastCiEvidenceSweep.plus(CI_EVIDENCE_SWEEP_EVERY).isAfter(now)) {
            return;
        }
        lastCiEvidenceSweep = now;
        try {
            ciEvidenceSweep.run(now);
        } catch (RuntimeException e) {
            LOG.warnf("supervisor: CI evidence sweep: %s", e.getClass().getSimpleName());
        }
    }

    private void guarded(Job job, Runnable work) {
        guarded(job.jobId(), job.state(), work);
    }

    private void guarded(String jobId, JobState state, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            // The exception can carry a path or a git message, never a secret (the runner redacts), but the log line
            // names only the class: the job stays as it was and the next tick tries again.
            LOG.warnf("supervisor: job %s (%s): %s", jobId, state, e.getClass().getSimpleName());
        }
    }

    private void superviseRunning(Job job, Instant now) {
        Optional<ContainerState> found = podman.inspect(containerName(job.jobId()));
        if (found.isEmpty()) {
            boolean leaseExpired = job.leaseUntil().map(until -> !until.isAfter(now)).orElse(true);
            if (job.containerId().isPresent() || leaseExpired) {
                markLost(job, job.containerId().isPresent() ? "CONTAINER_MISSING" : "NO_CONTAINER");
            } else {
                LOG.debugf("supervisor: job %s has no container yet, its lease runs until %s", job.jobId(), job.leaseUntil().orElse(now));
            }
            return;
        }
        ContainerState state = found.get();
        if (job.containerId().isEmpty()) {
            store.run(Durability.NORMAL, writer -> writer.transitionJob(
                    job.jobId(), JobState.RUNNING, JobPatch.to(JobState.RUNNING).setContainerId(state.containerId())));
        }
        Instant deadline = job.startedAt().orElse(now).plus(JchaosConfig.timeoutOf(config.timeout(), job.kind()));
        if (state.running()) {
            if (now.isAfter(deadline)) {
                LOG.debugf("supervisor: job %s passed its deadline %s, killing its container", job.jobId(), deadline);
                podman.kill(containerName(job.jobId()));
                reap(job, state, true);
            } else {
                LOG.debugf("supervisor: job %s is running, deadline %s, lease renewed", job.jobId(), deadline);
                store.run(Durability.NORMAL, writer -> writer.renewLease(job.jobId(), now.plus(leaseLength())));
            }
            return;
        }
        if (state.exitCode().isEmpty()) {
            LOG.debugf("supervisor: container of job %s is not running and has no exit code yet", job.jobId());
            return; // created but not started, or still stopping: look again on the next tick
        }
        // A container that ended after its deadline with a failure was ended by our kill (a retry of a reap that threw).
        boolean timedOut = state.exitCode().getAsInt() != 0
                && state.finishedAt().filter(deadline::isBefore).isPresent();
        reap(job, state, timedOut);
    }

    private void markLost(Job job, String reason) {
        LOG.debugf("supervisor: job %s is lost: %s", job.jobId(), reason);
        store.run(Durability.FULL, writer -> {
            if (writer.transitionJob(
                    job.jobId(),
                    JobState.RUNNING,
                    JobPatch.to(JobState.LOST).setFailureReason(reason).clearContainerId().clearLeaseUntil())) {
                writer.appendEvent(NewEvent.of(EventTypes.JOB_LOST).bug(job.bugId()).job(job.jobId()).with("failure_reason", reason));
                if (reason.equals("CONTAINER_MISSING") && job.containerId().isPresent()) {
                    // A container that existed and vanished ended abnormally (a reboot or a start failure is not a crash).
                    writer.appendEvent(NewEvent.of(EventTypes.CONTAINER_CRASH)
                            .bug(job.bugId())
                            .job(job.jobId())
                            .with("container_id", job.containerId().get())
                            .with("oom_killed", false)
                            .with("failure_reason", reason));
                }
            }
        });
    }

    /** A {@code LOST} or {@code INTERRUPTED} job runs again with the same attempt number and a fresh workspace. */
    private void requeue(Job job) {
        LOG.debugf("supervisor: requeueing job %s (%s), attempt %d", job.jobId(), job.state(), job.attempt());
        removeContainerQuietly(containerName(job.jobId()));
        removeIntakeRef(job);
        removeWorkspaces(job.jobId());
        removeJobDirectory(job.jobId());
        store.run(Durability.FULL, writer -> {
            if (writer.transitionJob(
                    job.jobId(),
                    job.state(),
                    JobPatch.to(JobState.QUEUED).clearContainerId().clearLeaseUntil().clearWorktreePath())) {
                writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                        .bug(job.bugId())
                        .job(job.jobId())
                        .with("kind", job.kind().wire())
                        .with("attempt", job.attempt())
                        .with("reason", "requeued after " + job.state().wire()));
            }
        });
    }

    /**
     * The worktree and job directory of a {@code FAILED} job are kept for {@code retention.failed-worktree}; the
     * store hands over only the jobs past it that still have a worktree path, which this sweep clears.
     */
    private void sweepFailed(FinishedJob job) {
        LOG.debugf("supervisor: removing the retained workspace of failed job %s", job.jobId());
        removeIntakeRef(job.kind(), job.jobId());
        removeWorkspaces(job.jobId());
        removeJobDirectory(job.jobId());
        store.run(Durability.NORMAL, writer -> writer.transitionJob(
                job.jobId(), JobState.FAILED, JobPatch.to(JobState.FAILED).clearWorktreePath()));
    }

    /**
     * The job directory of a {@code SUCCEEDED} job, and with it the job's intake ref in the mirror, is kept for
     * {@code retention.job-logs}; the store hands over only the jobs past it that are not yet swept. The ref goes
     * first, and the {@code swept_at} marker is written last, so a failure to delete the ref or the directory leaves
     * the job unmarked for the next sweep. The marker plays the role the missing directory played before it: once set,
     * the job costs no git run and no file system access per sweep.
     */
    private void sweepSucceeded(FinishedJob job, Instant now) {
        if (Files.exists(jobDirectory(job.jobId()), LinkOption.NOFOLLOW_LINKS)) {
            removeIntakeRef(job.kind(), job.jobId());
        }
        removeJobDirectory(job.jobId());
        store.run(Durability.NORMAL, writer -> writer.transitionJob(
                job.jobId(), JobState.SUCCEEDED, JobPatch.to(JobState.SUCCEEDED).setSweptAt(now)));
    }

    // ---- recovery (architecture 3.4.3 steps 1, 3, 4 and 5)

    /**
     * What {@link #recover} did.
     *
     * @param harvested  {@code RUNNING} jobs that ended and were processed as a normal completion
     * @param reattached {@code RUNNING} jobs whose container still runs: the next tick supervises them
     * @param lost       {@code RUNNING} jobs without a usable container, now {@code LOST}
     * @param requeued   {@code LOST} and {@code INTERRUPTED} jobs returned to {@code QUEUED} with the same attempt
     */
    public record Recovered(int harvested, int reattached, int lost, int requeued) {

        /** Whether the pass changed a job. */
        public boolean changedAnything() {
            return harvested + lost + requeued > 0;
        }
    }

    /** What {@link #restoreIntakeRef} found. */
    public enum Restored {
        /** The ref is in the mirror, or the job has none to restore. */
        PRESENT,
        /** The ref was fetched again from {@code result.bundle}. */
        RESTORED,
        /** The bundle is missing or fails the checks: the job runs again, and no attempt is consumed. */
        REQUEUED
    }

    /**
     * Recovery steps 3 to 5 for every {@code RUNNING} job, then for every {@code LOST} and {@code INTERRUPTED} job:
     * <ul>
     *   <li>the container exists and runs: the job stays {@code RUNNING} (reattach), its lease is renewed;</li>
     *   <li>the container exited: it is reaped as in any tick, so a valid {@code result.json} is processed normally;</li>
     *   <li>the container is gone but {@code result.json} is valid: the job is processed as a normal completion with
     *       exit code 0 (the container was removed after it finished);</li>
     *   <li>the container is gone and there is no valid result: the job is {@code LOST} if the machine rebooted, its
     *       lease expired, or it had a container (so it cannot still be starting); {@code LOST} and
     *       {@code INTERRUPTED} jobs run again with the same attempt number and a fresh workspace.</li>
     * </ul>
     *
     * @param rebooted whether the kernel boot id changed since the last start: no container survived
     */
    public synchronized Recovered recover(boolean rebooted) {
        draining = false;
        LOG.debugf("recovery: supervisor recovery started (machine rebooted: %s)", rebooted);
        Instant now = clock.instant();
        int harvested = 0;
        int reattached = 0;
        int lost = 0;
        for (Job job : store.jobsByState(Set.of(JobState.RUNNING))) {
            try {
                Optional<ContainerState> found = rebooted ? Optional.empty() : podman.inspect(containerName(job.jobId()));
                if (found.isPresent()) {
                    superviseRunning(job, now);
                } else if (!reapWithoutContainer(job)) {
                    boolean leaseExpired = job.leaseUntil().map(until -> !until.isAfter(now)).orElse(true);
                    if (rebooted || leaseExpired || job.containerId().isPresent()) {
                        markLost(job, rebooted ? "REBOOT" : job.containerId().isPresent() ? "CONTAINER_MISSING" : "NO_CONTAINER");
                    }
                }
                JobState after = store.job(job.jobId()).map(Job::state).orElse(JobState.RUNNING);
                switch (after) {
                    case RUNNING -> reattached++;
                    case LOST -> lost++;
                    default -> harvested++;
                }
            } catch (RuntimeException e) {
                LOG.warnf("recovery: job %s (%s): %s", job.jobId(), job.state(), e.getClass().getSimpleName());
            }
        }
        int requeued = 0;
        for (Job job : store.jobsByState(Set.of(JobState.LOST, JobState.INTERRUPTED))) {
            try {
                requeue(job);
                requeued++;
            } catch (RuntimeException e) {
                LOG.warnf("recovery: job %s (%s): %s", job.jobId(), job.state(), e.getClass().getSimpleName());
            }
        }
        LOG.debugf("recovery: supervisor recovery done: harvested %d, reattached %d, lost %d, requeued %d",
                harvested, reattached, lost, requeued);
        return new Recovered(harvested, reattached, lost, requeued);
    }

    /**
     * Recovery step 3 for a job whose container is gone: a valid {@code result.json} is processed as a normal
     * completion (a synthetic container that exited 0). Returns whether the job was processed.
     */
    private boolean reapWithoutContainer(Job job) {
        if (!job.kind().usesAgent()) {
            return false;
        }
        Optional<String> text = readResult(jobDirectory(job.jobId()));
        if (text.isEmpty()) {
            return false;
        }
        Trusted trusted = trustedInputsOf(job);
        ResultChecker.Checked checked = ResultChecker.check(text.get(), resultContext(job, trusted));
        if (!checked.valid()) {
            return false;
        }
        String name = containerName(job.jobId());
        reap(job, new ContainerState(
                job.containerId().orElse(name), name, false, OptionalInt.of(0), false, Optional.empty(), Optional.empty(), Map.of()),
                false);
        return true;
    }

    /**
     * Recovery step 1, after a mirror that was cloned again lost its {@code refs/jchaos/intake/*} refs: for every
     * {@code SUCCEEDED} {@code author} or {@code fix} job whose result is not processed yet, fetches the ref again
     * from {@code jobs/<id>/result.bundle}. A job whose bundle is missing or fails the checks is requeued.
     *
     * @return the number of refs restored plus the number of jobs requeued
     */
    public synchronized int restoreIntakeRefs() {
        Set<String> present = Set.copyOf(intake.listIntakeRefs());
        int changed = 0;
        for (Job job : unprocessedResults()) {
            if (!present.contains(job.jobId()) && restoreIntakeRef(job) != Restored.PRESENT) {
                changed++;
            }
        }
        return changed;
    }

    /** The newest {@code SUCCEEDED} {@code READY} author job of each {@code AUTHORING} candidate, and fix job of each {@code FIXING} one. */
    private List<Job> unprocessedResults() {
        List<Job> jobs = new ArrayList<>();
        for (Candidate candidate : store.candidatesByStatus(Set.of(CandidateStatus.AUTHORING, CandidateStatus.FIXING))) {
            JobKind kind = candidate.status() == CandidateStatus.AUTHORING ? JobKind.AUTHOR : JobKind.FIX;
            store.latestJob(candidate.bugId(), kind)
                    .filter(job -> job.state() == JobState.SUCCEEDED)
                    .filter(job -> readyResultOf(job).isPresent())
                    .ifPresent(jobs::add);
        }
        return jobs;
    }

    private Optional<JobResult> readyResultOf(Job job) {
        try {
            return job.resultJson()
                    .map(JobContract::parseResult)
                    .filter(result -> result.outcome() == Outcome.READY && result.headSha().isPresent());
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * Makes sure that the mirror holds the intake ref of a {@code SUCCEEDED} {@code READY} author or fix job (3.4.4
     * rows 1 and 2): present, restored from {@code result.bundle}, or the job is requeued without consuming an attempt.
     */
    public synchronized Restored restoreIntakeRef(Job job) {
        Optional<JobResult> result = readyResultOf(job);
        if (job.state() != JobState.SUCCEEDED || result.isEmpty()) {
            return Restored.PRESENT;
        }
        if (intake.listIntakeRefs().contains(job.jobId())) {
            return Restored.PRESENT;
        }
        Path bundle = jobDirectory(job.jobId()).resolve("result.bundle");
        Optional<String> base = trustedInputsOf(job).baseSha();
        if (base.isPresent() && Files.isRegularFile(bundle, LinkOption.NOFOLLOW_LINKS)) {
            IntakeRepository.Harvest restored = intake.restoreIntoMirror(
                    job.jobId(), bundle, base.get(), result.get().headSha().get(),
                    trustedInputsOf(job).gitIdentity(), secretValues());
            if (restored instanceof IntakeRepository.Harvest.Accepted) {
                return Restored.RESTORED;
            }
        }
        LOG.debugf("recovery: the intake ref of job %s cannot be restored, the job runs again", job.jobId());
        requeueSucceeded(job, "result_bundle_lost");
        return Restored.REQUEUED;
    }

    /**
     * Runs a {@code SUCCEEDED} job again with the same attempt number and a fresh workspace, because its result can no
     * longer be used (a lost bundle, a stale remote branch). No attempt is consumed.
     *
     * @param reason the {@code reason} of the {@code job_queued} event, for example {@code result_bundle_lost}
     */
    public synchronized void requeueSucceeded(Job job, String reason) {
        LOG.debugf("supervisor: requeueing succeeded job %s: %s", job.jobId(), reason);
        removeIntakeRef(job);
        removeWorkspaces(job.jobId());
        removeJobDirectory(job.jobId());
        store.run(Durability.FULL, writer -> {
            if (writer.transitionJob(
                    job.jobId(),
                    JobState.SUCCEEDED,
                    JobPatch.to(JobState.QUEUED)
                            .clearContainerId()
                            .clearLeaseUntil()
                            .clearWorktreePath()
                            .clearFinishedAt()
                            .clearResultJson())) {
                writer.appendEvent(NewEvent.of(EventTypes.JOB_QUEUED)
                        .bug(job.bugId())
                        .job(job.jobId())
                        .with("kind", job.kind().wire())
                        .with("attempt", job.attempt())
                        .with("reason", reason));
            }
        });
    }

    /**
     * Recovery step 5: removes the containers, worktrees and intake refs that belong to no job that needs them. A
     * container needs a {@code RUNNING} job; a worktree a {@code RUNNING} job, or a {@code FAILED} one that is kept for
     * {@code retention.failed-worktree}; an intake ref a {@code SUCCEEDED} job.
     *
     * @return how many containers, worktrees and refs were removed
     */
    public synchronized int sweepOrphans() {
        int removed = 0;
        for (ContainerState container : podman.listJobContainers()) {
            Optional<Job> owner = container.jobId().flatMap(store::job);
            if (owner.isEmpty() || owner.get().state() != JobState.RUNNING) {
                removeContainerQuietly(container.name());
                removed++;
            }
        }
        for (String jobId : mirror.listWorktrees()) {
            Optional<JobState> state = store.job(jobId).map(Job::state);
            if (state.isEmpty() || (state.get() != JobState.RUNNING && state.get() != JobState.FAILED)) {
                removeQuietly(jobId);
                removed++;
            }
        }
        for (String jobId : intake.listIntakeRefs()) {
            Optional<JobState> state = store.job(jobId).map(Job::state);
            if (state.isEmpty() || state.get() != JobState.SUCCEEDED) {
                intake.deleteMirrorRef(jobId);
                removed++;
            }
        }
        LOG.debugf("recovery: removed %d orphaned container(s), worktree(s) and intake ref(s)", removed);
        return removed;
    }

    // ---- reaping

    private void reap(Job job, ContainerState state, boolean timedOut) {
        String name = containerName(job.jobId());
        LOG.debugf("supervisor: reaping job %s (%s): exit code %s, OOM killed %s, timed out %s",
                job.jobId(), job.kind().wire(), state.exitCode().isPresent() ? state.exitCode().getAsInt() : "none",
                state.oomKilled(), timedOut);
        Path jobDirectory = jobDirectory(job.jobId());
        saveEvidence(name, jobDirectory);

        Trusted trusted = trustedInputsOf(job);
        List<String> rejections = new ArrayList<>();
        Optional<String> acceptedJson = Optional.empty();
        Optional<JobResult> accepted = Optional.empty();
        ResultState resultState = ResultState.MISSING;
        boolean exitedCleanly = !timedOut && !state.oomKilled() && state.exitCode().isPresent() && state.exitCode().getAsInt() == 0;
        if (job.kind().usesAgent() && exitedCleanly) {
            Optional<String> text = readResult(jobDirectory);
            if (text.isPresent()) {
                ResultChecker.Checked checked = ResultChecker.check(text.get(), resultContext(job, trusted));
                if (checked.valid() && job.kind() == JobKind.CI_ASSESS && !trusted.ciAssessComplete()) {
                    // Without the recorded head, run and PR there is nothing the result can be tied to.
                    resultState = ResultState.INVALID;
                    rejections.add("the job_started event of the job has no pr_number, head_sha and ci_run_id");
                } else if (checked.valid()) {
                    JobResult result = checked.result().get();
                    Optional<String> bundleProblem = harvest(job, result, jobDirectory, trusted);
                    if (bundleProblem.isEmpty()) {
                        resultState = ResultState.VALID;
                        accepted = Optional.of(result);
                        acceptedJson = Optional.of(withReviewedHead(job, result, text.get(), trusted));
                    } else {
                        resultState = ResultState.INVALID;
                        rejections.add(bundleProblem.get());
                    }
                } else {
                    resultState = ResultState.INVALID;
                    rejections.addAll(checked.problems());
                }
            }
        }

        List<String> bobTail = readBobTail(jobDirectory);
        Facts facts = new Facts(
                job.kind(),
                timedOut,
                state.oomKilled(),
                state.exitCode(),
                resultState,
                bobTail,
                readStderrTail(jobDirectory));
        Classification verdict = BobOutcomeClassifier.classify(facts);
        LOG.debugf("supervisor: job %s result is %s, verdict %s, %d rejection(s)",
                job.jobId(), resultState, verdict.verdict(), rejections.size());
        apply(job, state, verdict, accepted, acceptedJson, rejections, trusted);
        sessionCost(bobTail).ifPresent(cost -> store.run(
                Durability.NORMAL,
                writer -> writer.addUsage(
                        LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC),
                        OptionalLong.empty(),
                        OptionalDouble.of(cost),
                        OptionalInt.empty())));
        removeContainerQuietly(name);
    }

    /**
     * The Bobcoins the job used, {@code stats.session_costs} of the last {@code result} line of {@code bob.jsonl}. It is
     * reporting only, so a missing, foreign or implausible value is ignored.
     */
    private static Optional<Double> sessionCost(List<String> bobTail) {
        for (int i = bobTail.size() - 1; i >= 0; i--) {
            try {
                JsonNode event = JSON.readTree(bobTail.get(i));
                if (event == null || !"result".equals(event.path("type").asText())) {
                    continue;
                }
                JsonNode cost = event.path("stats").path("session_costs");
                return cost.isNumber() && cost.asDouble() >= 0 && Double.isFinite(cost.asDouble())
                        ? Optional.of(cost.asDouble())
                        : Optional.empty();
            } catch (IOException e) {
                // a truncated or foreign line
            }
        }
        return Optional.empty();
    }

    /** Verifies the bundle of a {@code READY} author or fix result and fetches it into the mirror. Empty means fine. */
    private Optional<String> harvest(Job job, JobResult result, Path jobDirectory, Trusted trusted) {
        boolean commits = result.outcome() == Outcome.READY && (job.kind() == JobKind.AUTHOR || job.kind() == JobKind.FIX);
        if (!commits) {
            return Optional.empty();
        }
        if (result.headSha().isEmpty() || trusted.baseSha().isEmpty()) {
            return Optional.of("no head_sha, or no recorded base_sha, to check the bundle against");
        }
        String jobId = job.jobId();
        intake.create(jobId);
        IntakeRepository.Harvest harvest = intake.harvest(
                jobId,
                jobDirectory.resolve("result.bundle"),
                trusted.baseSha().get(),
                result.headSha().get(),
                trusted.gitIdentity(),
                secretValues());
        return switch (harvest) {
            case IntakeRepository.Harvest.Accepted accepted -> {
                intake.fetchIntoMirror(jobId, accepted.headSha());
                yield Optional.empty();
            }
            case IntakeRepository.Harvest.Rejected rejected ->
                Optional.of("bundle " + rejected.reason() + ": " + rejected.detail());
        };
    }

    private void apply(
            Job job,
            ContainerState state,
            Classification verdict,
            Optional<JobResult> result,
            Optional<String> resultJson,
            List<String> rejections,
            Trusted trusted) {
        Instant now = clock.instant();
        OptionalInt exit = state.exitCode();
        switch (verdict.verdict()) {
            case SUCCEEDED -> {
                store.run(Durability.FULL, writer -> {
                    JobPatch patch = JobPatch.to(JobState.SUCCEEDED)
                            .setFinishedAt(now)
                            .clearFailureReason()
                            .clearContainerId()
                            .clearLeaseUntil()
                            .clearWorktreePath();
                    exit.ifPresent(patch::setExitCode);
                    resultJson.ifPresent(patch::setResultJson);
                    if (!writer.transitionJob(job.jobId(), JobState.RUNNING, patch)) {
                        return;
                    }
                    NewEvent succeeded = NewEvent.of(EventTypes.JOB_SUCCEEDED)
                            .bug(job.bugId())
                            .job(job.jobId())
                            .with("kind", job.kind().wire())
                            .with("attempt", job.attempt());
                    if (exit.isPresent()) {
                        succeeded = succeeded.with("exit_code", exit.getAsInt());
                    }
                    writer.appendEvent(succeeded);
                    result.ifPresent(r -> {
                        writer.appendEvent(NewEvent.of(EventTypes.RESULT_ACCEPTED)
                                .bug(job.bugId())
                                .job(job.jobId())
                                .with("outcome", r.outcome().name()));
                        if (job.kind() == JobKind.CI_ASSESS) {
                            writer.appendEvent(ciAssessed(job, r, trusted));
                        }
                    });
                    writer.removeSyncState(SyncKeys.BOB_UNAVAILABLE_STREAK);
                });
                removeWorkspaces(job.jobId());
            }
            case BOB_UNAVAILABLE -> {
                int streak = store.syncState(SyncKeys.BOB_UNAVAILABLE_STREAK).map(ContainerSupervisor::parseInt).orElse(0) + 1;
                Instant pausedUntil = now.plus(config.bob().outagePause());
                store.run(Durability.FULL, writer -> {
                    JobPatch patch = JobPatch.to(JobState.QUEUED)
                            .setFailureReason(Classification.BOB_UNAVAILABLE)
                            .clearContainerId()
                            .clearLeaseUntil()
                            .clearWorktreePath();
                    exit.ifPresent(patch::setExitCode);
                    if (!writer.transitionJob(job.jobId(), JobState.RUNNING, patch)) {
                        return;
                    }
                    writer.appendEvent(NewEvent.of(EventTypes.BOB_UNAVAILABLE)
                            .bug(job.bugId())
                            .job(job.jobId())
                            .with("kind", job.kind().wire())
                            .with("attempt", job.attempt())
                            .with("streak", streak));
                    writer.putSyncState(SyncKeys.BOB_UNAVAILABLE_STREAK, Integer.toString(streak));
                    // one paused event per outage pause: a further failure while it runs only extends it
                    boolean pauseRunning = writer.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL)
                            .map(String::strip)
                            .filter(text -> !text.isEmpty())
                            .map(text -> {
                                try {
                                    return now.isBefore(Instant.parse(text));
                                } catch (java.time.format.DateTimeParseException e) {
                                    return true;
                                }
                            })
                            .orElse(false);
                    writer.putSyncState(SyncKeys.DISPATCH_PAUSED_UNTIL, pausedUntil.toString());
                    if (!pauseRunning) {
                        writer.appendEvent(NewEvent.of(EventTypes.PAUSED)
                                .with("source", "bob_outage")
                                .with("until", pausedUntil.toString()));
                    }
                });
                removeWorkspaces(job.jobId());
            }
            case FAILED -> {
                String reason = verdict.failureReason().orElseThrow();
                boolean retry = job.attempt() < config.limits().maxAttempts();
                Instant notBefore = now.plus(backoffAfter(job.attempt()));
                LOG.debugf("supervisor: job %s failed (%s), attempt %d of %d, %s", job.jobId(), reason, job.attempt(),
                        config.limits().maxAttempts(), retry ? "retry not before " + notBefore : "no retry left");
                store.run(Durability.FULL, writer -> {
                    JobPatch patch = retry
                            ? JobPatch.to(JobState.QUEUED)
                                    .setAttempt(job.attempt() + 1)
                                    .setNotBefore(notBefore)
                                    .clearWorktreePath()
                            : JobPatch.to(JobState.FAILED).setFinishedAt(now);
                    patch.setFailureReason(reason).clearContainerId().clearLeaseUntil();
                    exit.ifPresent(patch::setExitCode);
                    if (!writer.transitionJob(job.jobId(), JobState.RUNNING, patch)) {
                        return;
                    }
                    if (!rejections.isEmpty()) {
                        writer.appendEvent(NewEvent.of(EventTypes.RESULT_REJECTED)
                                .bug(job.bugId())
                                .job(job.jobId())
                                .with("errors", rejections.subList(0, Math.min(rejections.size(), MAX_PROBLEMS_IN_EVENT))));
                    }
                    NewEvent failed = NewEvent.of(EventTypes.JOB_FAILED)
                            .bug(job.bugId())
                            .job(job.jobId())
                            .with("kind", job.kind().wire())
                            .with("attempt", job.attempt())
                            .with("failure_reason", reason)
                            .with("will_retry", retry);
                    if (exit.isPresent()) {
                        failed = failed.with("exit_code", exit.getAsInt());
                    }
                    if (retry) {
                        failed = failed.with("not_before", notBefore.toString());
                    }
                    writer.appendEvent(failed);
                    if (reason.equals(Classification.OOM_KILLED) || reason.startsWith(Classification.NON_ZERO_EXIT)) {
                        // Abnormal container end (OOM, a signal, a crash): the alert rule of 12 reads this event.
                        NewEvent crash = NewEvent.of(EventTypes.CONTAINER_CRASH)
                                .bug(job.bugId())
                                .job(job.jobId())
                                .with("container_id", state.containerId())
                                .with("oom_killed", state.oomKilled() || reason.equals(Classification.OOM_KILLED))
                                .with("failure_reason", reason);
                        if (exit.isPresent()) {
                            crash = crash.with("exit_code", exit.getAsInt());
                        }
                        writer.appendEvent(crash);
                    }
                    if (!retry && job.kind() == JobKind.CI_ASSESS) {
                        // Advisory: the candidate stays as it is and T8 proceeds (architecture 5.3, 8.3.1).
                        writer.appendEvent(ciAssessUnavailable(job, reason, trusted));
                    }
                    if (!retry && FAILS_CANDIDATE_WHEN_EXHAUSTED.contains(job.kind())) {
                        failCandidate(writer, job, reason);
                    }
                });
                if (retry) {
                    removeWorkspaces(job.jobId());
                } else {
                    intake.delete(job.jobId()); // the worktree and job directory stay for diagnosis, the intake need not
                }
            }
        }
    }

    /**
     * A {@code triage}, {@code author} or {@code fix} job exhausted its attempts: the candidate becomes {@code failed}
     * with the failure reason of the job (architecture 5.3, 4.2.1). The publication loop then mirrors the status and
     * closes the issue. A candidate that is already terminal, or that does not exist, is left alone. A {@code review}
     * that exhausts its attempts leaves the candidate as it is: a new head SHA gets a new review, and the operator can
     * {@code cancel} the candidate.
     */
    private static void failCandidate(StateWriter writer, Job job, String reason) {
        Optional<Candidate> candidate = writer.candidate(job.bugId());
        if (candidate.isEmpty() || candidate.get().status().isTerminal()) {
            return;
        }
        CandidateStatus from = candidate.get().status();
        if (writer.updateCandidate(job.bugId(), Optional.of(from), CandidatePatch.status(CandidateStatus.FAILED).setFailureReason(reason))) {
            writer.appendEvent(NewEvent.of(EventTypes.STATUS_CHANGED)
                    .bug(job.bugId())
                    .job(job.jobId())
                    .with("from", from.wire())
                    .with("to", CandidateStatus.FAILED.wire())
                    .with("reason", reason));
        }
    }

    /**
     * {@code ci_assessed}: a {@code ci-assess} result was accepted as valid. The head, run and PR are those of the
     * {@code job_started} event; {@code failed_jobs} are the job names the agent assessed, which the waiver check
     * compares with the failed jobs of {@code ci_runs} (W3).
     */
    private static NewEvent ciAssessed(Job job, JobResult result, Trusted trusted) {
        return NewEvent.of(EventTypes.CI_ASSESSED)
                .bug(job.bugId())
                .job(job.jobId())
                .with("head_sha", trusted.headSha().orElse(""))
                .with("run_id", trusted.ciRunId().orElse(0))
                .with("pr_number", trusted.prNumber().orElse(0))
                .with("outcome", result.outcome().name())
                .with("confidence", result.confidence().map(Enum::name).orElse(""))
                .with("failed_jobs", result.failures().stream().map(JobResult.Failure::job).toList());
    }

    /** {@code ci_assess_unavailable}: the {@code ci-assess} job exhausted its attempts, so T8 proceeds. */
    private static NewEvent ciAssessUnavailable(Job job, String failureReason, Trusted trusted) {
        return NewEvent.of(EventTypes.CI_ASSESS_UNAVAILABLE)
                .bug(job.bugId())
                .job(job.jobId())
                .with("head_sha", trusted.headSha().orElse(""))
                .with("run_id", trusted.ciRunId().orElse(0))
                .with("pr_number", trusted.prNumber().orElse(0))
                .with("failure_reason", failureReason);
    }

    private Duration backoffAfter(int failedAttempt) {
        List<Duration> backoff = config.retry().backoff();
        return backoff.isEmpty() ? Duration.ZERO : backoff.get(Math.min(failedAttempt - 1, backoff.size() - 1));
    }

    // ---- evidence and inputs

    private void saveEvidence(String name, Path jobDirectory) {
        try {
            podman.saveLogs(name, jobDirectory.resolve("container-stderr.log"));
        } catch (RuntimeException e) {
            LOG.warnf("supervisor: no logs of %s: %s", name, e.getClass().getSimpleName());
        }
        try {
            Optional<String> inspect = podman.inspectJson(name);
            if (inspect.isPresent()) {
                UntrustedFiles.replace(jobDirectory.resolve("inspect.json"), inspect.get().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException e) {
            LOG.warnf("supervisor: no inspect output of %s: %s", name, e.getClass().getSimpleName());
        }
    }

    private Optional<String> readResult(Path jobDirectory) {
        try {
            return UntrustedFiles.readText(jobDirectory.resolve("result.json"), MAX_RESULT_BYTES);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read result.json", e);
        }
    }

    private List<String> readBobTail(Path jobDirectory) {
        try {
            return UntrustedFiles.tailLines(jobDirectory.resolve("bob.jsonl"), BOB_JSONL_WINDOW, BOB_JSONL_LINES);
        } catch (IOException e) {
            return List.of();
        }
    }

    private String readStderrTail(Path jobDirectory) {
        try {
            return UntrustedFiles.tailText(jobDirectory.resolve("container-stderr.log"), STDERR_WINDOW);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * The context of the result checks. For a {@code review} the worktree {@code HEAD} is the head the daemon started
     * the job at (the worktree is detached there and the reviewer makes no commit), so a result that names another
     * head is invalid.
     */
    private ResultContext resultContext(Job job, Trusted trusted) {
        Optional<String> worktreeHead = job.kind() == JobKind.REVIEW ? trusted.headSha() : Optional.empty();
        return new ResultContext(
                job.kind(), job.bugId(), worktreeHead, trusted.ciRetriggersLeft(), UpstreamCommits.of(mirror));
    }

    /**
     * A review result says which head it judged: the reviewer skill leaves {@code head_sha} out, so the daemon adds the
     * head it started the job at. The review comment, the review trigger and the merge gate (G1) read it from the
     * stored result.
     */
    private static String withReviewedHead(Job job, JobResult result, String json, Trusted trusted) {
        if (job.kind() != JobKind.REVIEW || result.headSha().isPresent() || trusted.headSha().isEmpty()) {
            return json;
        }
        try {
            JsonNode node = JSON.readTree(json);
            if (node instanceof ObjectNode object) {
                object.put("head_sha", trusted.headSha().get());
                return JSON.writeValueAsString(object);
            }
        } catch (IOException e) {
            LOG.warnf("cannot add head_sha to the review result of job %s", job.jobId());
        }
        return json;
    }

    /** The inputs recorded by the daemon itself in the {@code job_started} event of the latest attempt. */
    private record Trusted(
            Optional<String> baseSha,
            Optional<String> headSha,
            OptionalInt ciRetriggersLeft,
            OptionalInt prNumber,
            OptionalLong ciRunId,
            GitIdentity gitIdentity) {

        /** Whether the three values of a {@code ci-assess} job are recorded. */
        boolean ciAssessComplete() {
            return headSha.isPresent() && prNumber.isPresent() && ciRunId.isPresent();
        }
    }

    private Trusted trustedInputsOf(Job job) {
        for (Event event : eventsOfJob(job)) {
            if (event.type().equals(EventTypes.JOB_STARTED) && event.detailJson().isPresent()) {
                try {
                    JsonNode detail = JSON.readTree(event.detailJson().get());
                    Optional<String> base = detail.hasNonNull(BASE_SHA) ? Optional.of(detail.get(BASE_SHA).asText()) : Optional.empty();
                    Optional<String> head = detail.hasNonNull(HEAD_SHA) ? Optional.of(detail.get(HEAD_SHA).asText()) : Optional.empty();
                    OptionalInt left = detail.hasNonNull(CI_RETRIGGERS_LEFT)
                            ? OptionalInt.of(detail.get(CI_RETRIGGERS_LEFT).asInt())
                            : OptionalInt.empty();
                    OptionalInt pr = detail.hasNonNull(PR_NUMBER) ? OptionalInt.of(detail.get(PR_NUMBER).asInt()) : OptionalInt.empty();
                    OptionalLong run = detail.hasNonNull(CI_RUN_ID) ? OptionalLong.of(detail.get(CI_RUN_ID).asLong()) : OptionalLong.empty();
                    return new Trusted(base, head, left, pr, run, recordedIdentity(detail));
                } catch (IOException e) {
                    break;
                }
            }
        }
        return new Trusted(
                Optional.empty(), Optional.empty(), OptionalInt.empty(), OptionalInt.empty(), OptionalLong.empty(),
                GitIdentity.DEFAULT);
    }

    private static Map<String, String> identityDetail(GitIdentity identity) {
        Map<String, String> detail = new LinkedHashMap<>();
        detail.put("name", identity.name());
        detail.put("email", identity.email());
        return detail;
    }

    /**
     * The identity recorded in a {@code job_started} event. Events of jobs started before the identity was recorded
     * (or with a value that is not a valid identity) mean {@link GitIdentity#DEFAULT}, the only identity that existed.
     */
    private static GitIdentity recordedIdentity(JsonNode detail) {
        JsonNode recorded = detail.path(GIT_IDENTITY);
        if (recorded.hasNonNull("name") && recorded.hasNonNull("email")) {
            try {
                return new GitIdentity(recorded.get("name").asText(), recorded.get("email").asText());
            } catch (IllegalArgumentException e) {
                LOG.warn("a job_started event records an invalid git identity; using the default");
            }
        }
        return GitIdentity.DEFAULT;
    }

    /** The events of one job, newest first. */
    private List<Event> eventsOfJob(Job job) {
        return store.eventsOf(job.bugId(), EVENT_SCAN).stream()
                .filter(event -> event.jobId().filter(job.jobId()::equals).isPresent())
                .toList();
    }

    // ---- paths and cleanup

    private Path jobDirectory(String jobId) {
        return config.home().resolve("jobs").resolve(jobId);
    }

    private Duration leaseLength() {
        return config.supervisor().interval().multipliedBy(LEASE_TICKS);
    }

    /** Deletes the mirror ref that the harvest of an {@code author} or {@code fix} job created (the other kinds have none). */
    private void removeIntakeRef(Job job) {
        removeIntakeRef(job.kind(), job.jobId());
    }

    private void removeIntakeRef(JobKind kind, String jobId) {
        if (kind == JobKind.AUTHOR || kind == JobKind.FIX) {
            intake.deleteMirrorRef(jobId);
        }
    }

    private void removeWorkspaces(String jobId) {
        mirror.removeWorktree(jobId);
        intake.delete(jobId);
    }

    private void removeJobDirectory(String jobId) {
        try {
            SafeDelete.deleteTree(config.home(), jobDirectory(jobId));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot delete the job directory", e);
        }
    }

    private void removeQuietly(String jobId) {
        try {
            removeWorkspaces(jobId);
        } catch (RuntimeException e) {
            LOG.warnf("supervisor: cleanup of job %s failed: %s", jobId, e.getClass().getSimpleName());
        }
    }

    private void removeContainerQuietly(String name) {
        try {
            podman.remove(name);
        } catch (RuntimeException e) {
            LOG.warnf("supervisor: cannot remove container %s: %s", name, e.getClass().getSimpleName());
        }
    }

    private static int parseInt(String text) {
        try {
            return Integer.parseInt(text.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
