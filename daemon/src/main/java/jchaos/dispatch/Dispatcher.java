package jchaos.dispatch;

import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.github.GitHubAuthException;
import jchaos.model.CandidateStatus;
import jchaos.model.JobState;
import jchaos.ops.CommandConsumer;
import jchaos.ops.CommandFiles;
import jchaos.store.Candidate;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.ContainerSupervisor;
import jchaos.supervisor.LaunchRequest;
import jchaos.supervisor.LaunchResult;
import org.jboss.logging.Logger;

/**
 * The dispatch loop (architecture 5.3, 3.2). One tick, every
 * {@code jchaos.supervisor.interval}:
 *
 * <ol>
 *   <li>consume the operator command files ({@link CommandConsumer}, architecture 14.4),
 *   <li>run the supervisor ({@link ContainerSupervisor#tick}): reap, time out, renew leases, requeue,
 *   <li>read the {@code QUEUED} jobs and the facts of the rules,
 *   <li>apply the rules ({@link DispatchRules#select}),
 *   <li>launch each selected job ({@link ContainerSupervisor#launch}).
 * </ol>
 *
 * <p>The three steps fail independently: an error in one is logged (the class name only) and the next still runs. The
 * scheduler starts halted and is resumed after the recovery pass (architecture 3.1.1), so nothing here runs before
 * recovery has finished.
 */
@ApplicationScoped
public class Dispatcher {

    private static final Logger LOG = Logger.getLogger(Dispatcher.class);
    private static final long BYTES_PER_GB = 1L << 30;

    /**
     * The candidate statuses that have an open backport PR (rule 6). A candidate that is {@code authoring} with a
     * finished {@code author} job and no PR yet is not counted, so the ceiling can be exceeded for the short window
     * until the publication loop opens the PR. This is accepted (architecture 5.3 rule 6).
     */
    static final Set<CandidateStatus> OPEN_PR_STATUSES = EnumSet.of(
            CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING, CandidateStatus.FIXING, CandidateStatus.MERGING);

    private final StateStore store;
    private final JchaosConfig config;
    private final Clock clock;
    private final ContainerSupervisor supervisor;
    private final CommandConsumer commands;
    private final LaunchPlanner planner;

    @Inject
    public Dispatcher(
            StateStore store,
            JchaosConfig config,
            Clock clock,
            ContainerSupervisor supervisor,
            CommandConsumer commands,
            LaunchPlanner planner) {
        this.store = store;
        this.config = config;
        this.clock = clock;
        this.supervisor = supervisor;
        this.commands = commands;
        this.planner = planner;
    }

    @Scheduled(every = "{jchaos.supervisor.interval}", concurrentExecution = ConcurrentExecution.SKIP)
    void scheduledTick() {
        tick();
    }

    /** One pass of the loop. */
    public synchronized void tick() {
        LOG.debugf("dispatcher: tick started (commands, supervisor, dispatch)");
        guarded("commands", commands::processPending);
        guarded("supervisor", supervisor::tick);
        guarded("dispatch", this::dispatch);
        LOG.debugf("dispatcher: tick finished");
    }

    private static void guarded(String step, Runnable work) {
        LOG.debugf("dispatcher: step %s started", step);
        try {
            work.run();
        } catch (GitHubAuthException e) {
            // The message names the request and GitHub's reason, never the token (see GitHubAuthException).
            LOG.warnf("dispatcher: %s failed: GitHubAuthException: %s", step, e.getMessage());
        } catch (RuntimeException e) {
            LOG.warnf("dispatcher: %s failed: %s", step, e.getClass().getSimpleName());
        }
    }

    /**
     * Steps 3 to 5 of the tick: applies the rules to the queue and launches what they select.
     *
     * @return the ids of the jobs that were started, in launch order
     */
    public synchronized List<String> dispatch() {
        Instant now = clock.instant();
        boolean pauseFile = Files.exists(config.home().resolve(CommandFiles.PAUSE_FILE));
        recordPauseSources(pauseFile, now);
        boolean paused = DispatchRules.isPaused(
                pauseFile,
                store.syncState(SyncKeys.DISPATCH_PAUSED),
                store.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL),
                now);
        if (paused) {
            LOG.debugf("dispatcher: dispatching is paused (PAUSE file present: %s), no job is started", pauseFile);
            return List.of();
        }
        List<Job> queuedJobs = store.jobsByState(Set.of(JobState.QUEUED));
        if (queuedJobs.isEmpty()) {
            LOG.debugf("dispatcher: no queued job");
            return List.of();
        }
        LOG.debugf("dispatcher: %d queued job(s)", queuedJobs.size());
        if (freeBytes() < (long) config.limits().minFreeGb() * BYTES_PER_GB) {
            LOG.debugf("dispatcher: free space is below limits.min-free-gb, no job is started");
            return List.of();
        }

        Map<String, Optional<Candidate>> candidates = new HashMap<>();
        List<DispatchRules.Queued> queued = new ArrayList<>();
        for (Job job : queuedJobs) {
            Optional<Candidate> candidate = candidates.computeIfAbsent(job.bugId(), store::candidate);
            boolean security = candidate.map(c -> c.security() || dependsOnSecurity(c.bugId())).orElse(false);
            queued.add(new DispatchRules.Queued(job, security, candidate.map(Candidate::createdAt).orElse(job.createdAt())));
        }
        JchaosConfig.Limits limits = config.limits();
        DispatchRules.Snapshot snapshot = new DispatchRules.Snapshot(
                config.mode(),
                false,
                now,
                new DispatchRules.Limits(limits.maxContainers(), limits.maxTriageContainers(), limits.maxOpenPrs()),
                store.candidatesByStatus(OPEN_PR_STATUSES).size(),
                store.jobsByState(EnumSet.of(JobState.RUNNING, JobState.LOST, JobState.INTERRUPTED)),
                queued);

        List<String> started = new ArrayList<>();
        List<DispatchRules.Queued> selection = DispatchRules.select(snapshot);
        LOG.debugf("dispatcher: %d of %d queued job(s) selected to start (in flight %d, open PRs %d)",
                selection.size(), queued.size(), snapshot.inFlight().size(), snapshot.openPrs());
        for (DispatchRules.Queued selected : selection) {
            Job job = selected.job();
            try {
                Optional<LaunchRequest> request = planner.plan(job, candidates.get(job.bugId()));
                if (request.isEmpty()) {
                    LOG.debugf("dispatcher: job %s (%s) cannot be planned yet", job.jobId(), job.kind().wire());
                    continue;
                }
                LaunchResult result = supervisor.launch(request.get());
                if (result == LaunchResult.STARTED) {
                    LOG.debugf("dispatcher: job %s (%s) of %s started", job.jobId(), job.kind().wire(), job.bugId());
                    started.add(job.jobId());
                } else {
                    LOG.infof("dispatcher: job %s was not started: %s", job.jobId(), result);
                }
            } catch (GitHubAuthException e) {
                LOG.warnf("dispatcher: job %s: GitHubAuthException: %s", job.jobId(), e.getMessage());
            } catch (RuntimeException e) {
                LOG.warnf("dispatcher: job %s: %s", job.jobId(), e.getClass().getSimpleName());
            }
        }
        return started;
    }

    /** Free bytes on the file system that holds {@code $JCHAOS_HOME} (architecture 9, disk guard). */
    private long freeBytes() {
        try {
            return Files.getFileStore(config.home()).getUsableSpace();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the free space", e);
        }
    }

    /**
     * Writes {@code paused} or {@code resumed} for the two pause sources that the dispatcher sees by itself: the
     * {@code PAUSE} file (source {@code file}) and the end of a Bob-outage pause (source {@code bob_outage}, which
     * also clears {@code dispatch_paused_until}). An unreadable {@code dispatch_paused_until} stays, as it fails closed.
     */
    private void recordPauseSources(boolean pauseFile, Instant now) {
        boolean fileSeen = store.syncState(SyncKeys.PAUSE_FILE_SEEN).filter("true"::equals).isPresent();
        boolean outageEnded = store.syncState(SyncKeys.DISPATCH_PAUSED_UNTIL)
                .map(String::strip)
                .filter(text -> !text.isEmpty())
                .map(text -> {
                    try {
                        return !now.isBefore(Instant.parse(text));
                    } catch (DateTimeParseException e) {
                        return false;
                    }
                })
                .orElse(false);
        if (pauseFile == fileSeen && !outageEnded) {
            return;
        }
        store.run(Durability.NORMAL, writer -> {
            if (pauseFile != fileSeen) {
                writer.putSyncState(SyncKeys.PAUSE_FILE_SEEN, String.valueOf(pauseFile));
                writer.appendEvent(NewEvent.of(pauseFile ? EventTypes.PAUSED : EventTypes.RESUMED).with("source", "file"));
            }
            if (outageEnded) {
                writer.removeSyncState(SyncKeys.DISPATCH_PAUSED_UNTIL);
                writer.appendEvent(NewEvent.of(EventTypes.RESUMED).with("source", "bob_outage"));
            }
        });
    }

    /**
     * Whether a candidate that depends on {@code bugId}, directly or through other candidates, is {@code cpu-security}:
     * a prerequisite takes the flag of its dependent for the priority and the open-PR ceiling (architecture 5.3.1).
     */
    private boolean dependsOnSecurity(String bugId) {
        Set<String> seen = new HashSet<>(Set.of(bugId));
        Deque<String> work = new ArrayDeque<>(List.of(bugId));
        while (!work.isEmpty()) {
            for (CandidatePrerequisite edge : store.dependentsOf(work.poll())) {
                if (seen.add(edge.bugId())) {
                    if (store.candidate(edge.bugId()).filter(Candidate::security).isPresent()) {
                        return true;
                    }
                    work.add(edge.bugId());
                }
            }
        }
        return false;
    }
}
