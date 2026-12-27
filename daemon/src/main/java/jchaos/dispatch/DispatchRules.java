package jchaos.dispatch;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import jchaos.config.Mode;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.store.Job;

/**
 * The dispatch rules of architecture 5.3 as pure functions: no clock, no store, no file system. {@link Dispatcher}
 * gathers the facts and passes them in, so every rule can be tested alone.
 *
 * <p>The rules, in the order of the document: (1) pause and mode, (2) concurrency cap with the triage cap and the slot
 * reserved for {@code review}, {@code fix} and {@code ci-assess}, (3) one non-terminal job per bug, (4) priority order, (5) backoff
 * ({@code not_before}), (6) the open-PR ceiling. {@link #select} applies all of them to a queue.
 */
public final class DispatchRules {

    private DispatchRules() {}

    /**
     * The numeric limits of rules 2 and 6.
     *
     * @param maxContainers        {@code limits.max-containers}
     * @param maxTriageContainers  {@code limits.max-triage-containers}
     * @param maxOpenPrs           {@code limits.max-open-prs}
     */
    public record Limits(int maxContainers, int maxTriageContainers, int maxOpenPrs) {}

    /**
     * A {@code QUEUED} job with what rules 4 and 6 need to know about its candidate.
     *
     * @param job          the job
     * @param security     the candidate is {@code cpu-security}, or a prerequisite of one (architecture 5.3.1)
     * @param discoveredAt when the candidate was discovered, for the order of {@code author} jobs
     */
    public record Queued(Job job, boolean security, Instant discoveredAt) {}

    /**
     * The running containers by the groups that rule 2 counts. {@code reviewOrFix} counts the kinds that share the
     * reserved slot: {@code review}, {@code fix} and {@code ci-assess}.
     */
    public record Running(int total, int triage, int reviewOrFix) {

        public static final Running NONE = new Running(0, 0, 0);

        /** The counts after one more job of {@code kind} started. */
        public Running with(JobKind kind) {
            return new Running(
                    total + 1,
                    triage + (kind == JobKind.TRIAGE ? 1 : 0),
                    reviewOrFix + (usesReservedSlot(kind) ? 1 : 0));
        }

        /** The running jobs that do not use the slot reserved for {@code review}, {@code fix} and {@code ci-assess}. */
        int others() {
            return total - reviewOrFix;
        }
    }

    /**
     * Everything {@link #select} reads.
     *
     * @param mode     the operating mode
     * @param paused   rule 1: see {@link #isPaused}
     * @param now      the time that {@code not_before} is compared with
     * @param limits   the limits
     * @param openPrs  the number of open backport PRs
     * @param inFlight the jobs that are not {@code QUEUED} and not terminal ({@code RUNNING}, {@code LOST},
     *                 {@code INTERRUPTED}). Only {@code RUNNING} ones hold a container, all of them hold their bug
     * @param queued   the {@code QUEUED} jobs
     */
    public record Snapshot(
            Mode mode, boolean paused, Instant now, Limits limits, int openPrs, List<Job> inFlight, List<Queued> queued) {

        public Snapshot {
            inFlight = List.copyOf(inFlight);
            queued = List.copyOf(queued);
        }
    }

    // ---- rule 1: pause and mode

    /**
     * Whether dispatching is paused: the {@code PAUSE} file exists, the operator command {@code pause} is in effect
     * ({@code dispatch_paused} is {@code true}), or a Bob-outage pause runs ({@code dispatch_paused_until} is in the
     * future). A {@code dispatch_paused_until} that is not an instant counts as paused: a kill switch fails closed, and
     * {@code jchaosctl resume} clears it.
     */
    public static boolean isPaused(
            boolean pauseFile, Optional<String> dispatchPaused, Optional<String> dispatchPausedUntil, Instant now) {
        if (pauseFile || dispatchPaused.filter("true"::equals).isPresent()) {
            return true;
        }
        return dispatchPausedUntil.map(String::strip).filter(text -> !text.isEmpty()).map(text -> {
            try {
                return now.isBefore(Instant.parse(text));
            } catch (DateTimeParseException e) {
                return true;
            }
        }).orElse(false);
    }

    /** Stage mode starts only {@code triage} jobs, whatever is in the queue (architecture 3.5.4). */
    public static boolean modeAllows(Mode mode, JobKind kind) {
        return mode == Mode.PRODUCTION || kind == JobKind.TRIAGE;
    }

    // ---- rule 2: concurrency cap

    /**
     * Whether one more job of {@code kind} may start. At most {@code maxContainers} run, at most
     * {@code maxTriageContainers} of them {@code triage}, and while a {@code review}, {@code fix} or {@code ci-assess}
     * job runs or waits ({@code reserveActive}) one slot is kept for that group, so no other kind takes the last slot.
     */
    public static boolean hasCapacity(JobKind kind, Running running, boolean reserveActive, Limits limits) {
        if (running.total() + 1 > limits.maxContainers()) {
            return false;
        }
        if (kind == JobKind.TRIAGE && running.triage() + 1 > limits.maxTriageContainers()) {
            return false;
        }
        return usesReservedSlot(kind) || !reserveActive || running.others() + 1 <= limits.maxContainers() - 1;
    }

    // ---- rule 3: per-bug exclusivity

    /** Whether the bug has no other non-terminal job that is running or in transit. */
    public static boolean bugIsFree(String bugId, Set<String> busyBugs) {
        return !busyBugs.contains(bugId);
    }

    // ---- rule 4: priority order

    /**
     * {@code cpu-security} items first, then {@code fix}, {@code ci-assess} (an approved PR waiting on it is the
     * closest to merging), {@code review}, {@code release}, {@code triage}, and {@code author} by oldest discovery
     * (architecture 5.3 rule 4). Ties break on the creation time and the
     * job id, so the order is total and repeatable.
     */
    public static final Comparator<Queued> PRIORITY = Comparator.<Queued>comparingInt(q -> q.security() ? 0 : 1)
            .thenComparingInt(q -> rank(q.job().kind()))
            .thenComparing(Queued::discoveredAt)
            .thenComparing(q -> q.job().createdAt())
            .thenComparing(q -> q.job().jobId());

    private static int rank(JobKind kind) {
        return switch (kind) {
            case FIX -> 0;
            case CI_ASSESS -> 1;
            case REVIEW -> 2;
            case RELEASE -> 3;
            case TRIAGE -> 4;
            case AUTHOR -> 5;
        };
    }

    // ---- rule 5: backoff

    /** Whether the job is {@code QUEUED} and its persisted backoff ({@code not_before}) has passed. */
    public static boolean isDue(Job job, Instant now) {
        return job.state() == JobState.QUEUED && job.notBefore().filter(now::isBefore).isEmpty();
    }

    // ---- rule 6: open-PR ceiling

    /**
     * Whether the ceiling lets the job start. Only {@code author} jobs wait for it, and {@code cpu-security} ones are
     * exempt. {@code review}, {@code fix} and {@code ci-assess} are never held, so existing PRs can always reach a terminal state.
     * The ceiling is soft: {@code openPrs} does not include a candidate whose {@code author} job finished and whose PR
     * is not opened yet (architecture 5.3 rule 6).
     */
    public static boolean ceilingAllows(JobKind kind, boolean security, int openPrs, int maxOpenPrs) {
        return kind != JobKind.AUTHOR || security || openPrs < maxOpenPrs;
    }

    // ---- all rules

    /** The jobs to start now, in the order to start them. */
    public static List<Queued> select(Snapshot snapshot) {
        if (snapshot.paused()) {
            return List.of();
        }
        Instant now = snapshot.now();
        Limits limits = snapshot.limits();

        Running running = Running.NONE;
        Set<String> busy = new HashSet<>();
        for (Job job : snapshot.inFlight()) {
            busy.add(job.bugId());
            if (job.state() == JobState.RUNNING) {
                running = running.with(job.kind());
            }
        }

        List<Queued> eligible = snapshot.queued().stream()
                .filter(q -> isDue(q.job(), now))
                .filter(q -> modeAllows(snapshot.mode(), q.job().kind()))
                .filter(q -> ceilingAllows(q.job().kind(), q.security(), snapshot.openPrs(), limits.maxOpenPrs()))
                .sorted(PRIORITY)
                .toList();

        // One job per bug: the best one of each bug that has nothing running.
        List<Queued> candidates = new ArrayList<>();
        for (Queued queued : eligible) {
            if (bugIsFree(queued.job().bugId(), busy)) {
                busy.add(queued.job().bugId());
                candidates.add(queued);
            }
        }

        boolean reserveActive = running.reviewOrFix() > 0
                || candidates.stream().anyMatch(q -> usesReservedSlot(q.job().kind()));

        List<Queued> selected = new ArrayList<>();
        for (Queued queued : candidates) {
            JobKind kind = queued.job().kind();
            if (hasCapacity(kind, running, reserveActive, limits)) {
                selected.add(queued);
                running = running.with(kind);
            }
        }
        return selected;
    }

    /** The kinds that run on an open PR and share the slot reserved by rule 2. */
    private static boolean usesReservedSlot(JobKind kind) {
        return kind == JobKind.REVIEW || kind == JobKind.FIX || kind == JobKind.CI_ASSESS;
    }
}
