package jchaos.ops;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.git.IntakeRepository;
import jchaos.git.MirrorManager;
import jchaos.git.SafeDelete;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import org.jboss.logging.Logger;

/**
 * The disk guard (architecture 9, 14.4): the collection behind {@code jchaosctl gc} and behind the periodic check of
 * the free space. It acts regardless of {@code retention.job-logs} and {@code retention.failed-worktree}, in this order:
 * <ol>
 *   <li>the worktrees (with the intake repositories) of finished, that is {@code SUCCEEDED} and {@code FAILED}, jobs;</li>
 *   <li>the job directories of {@code SUCCEEDED} jobs, oldest first, then those of {@code FAILED} jobs, oldest first,
 *       each with the job's intake ref in the mirror. A {@code SUCCEEDED} {@code author} or {@code fix} job whose result
 *       is not processed yet keeps its directory and its ref, which are the only anchor of the harvested commits;</li>
 *   <li>the shared ccache, pruned to {@code limits.ccache-gb} (oldest files first);</li>
 *   <li>{@code git gc} of the mirror, and only while no job is {@code RUNNING}.</li>
 * </ol>
 * A step that fails is logged and the next one still runs. The result is one {@code disk_guard} event.
 */
@ApplicationScoped
public class DiskGuard {

    private static final Logger LOG = Logger.getLogger(DiskGuard.class);
    private static final long BYTES_PER_GB = 1L << 30;

    /**
     * What a collection removed.
     *
     * @param worktrees      worktrees of finished jobs
     * @param jobDirectories job directories
     * @param ccacheBytes    bytes removed from the ccache
     * @param mirrorGc       whether {@code git gc} ran on the mirror
     */
    public record Collected(int worktrees, int jobDirectories, long ccacheBytes, boolean mirrorGc) {}

    private final StateStore store;
    private final MirrorManager mirror;
    private final IntakeRepository intake;
    private final JchaosConfig config;

    @Inject
    public DiskGuard(StateStore store, MirrorManager mirror, IntakeRepository intake, JchaosConfig config) {
        this.store = store;
        this.mirror = mirror;
        this.intake = intake;
        this.config = config;
    }

    /** A guard that only records the free space ({@code collect} prunes nothing without the configuration). */
    public DiskGuard(StateStore store, MirrorManager mirror) {
        this(store, mirror, null, null);
    }

    /** Every five minutes: collects when the free space is below {@code limits.min-free-gb}. */
    @Scheduled(every = "5m", identity = "jchaos-disk-guard", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledCheck() {
        if (config == null) {
            return;
        }
        try {
            long freeGb = mirror.freeBytes() / BYTES_PER_GB;
            if (mirror.freeBytes() < config.limits().minFreeGb() * BYTES_PER_GB) {
                LOG.debugf("disk guard: %d GB free is below limits.min-free-gb (%d), collecting", freeGb, config.limits().minFreeGb());
                collect("low_space");
            } else {
                LOG.debugf("disk guard: %d GB free, limits.min-free-gb is %d, nothing to collect", freeGb, config.limits().minFreeGb());
            }
        } catch (RuntimeException e) {
            LOG.warnf("the disk guard failed: %s", e.getClass().getSimpleName());
        }
    }

    /** Runs the collection now ({@code jchaosctl gc}). */
    public void collect() {
        collect("command");
    }

    /** Runs the collection; {@code source} is recorded in the {@code disk_guard} event. */
    public synchronized Collected collect(String source) {
        LOG.debugf("disk guard: collection started (source %s)", source);
        Collected collected = config == null ? new Collected(0, 0, 0, false) : prune();
        NewEvent event = NewEvent.of(EventTypes.DISK_GUARD)
                .with("free_gb", mirror.freeBytes() / BYTES_PER_GB)
                .with("source", source);
        if (config != null) {
            event = event.with("worktrees", collected.worktrees())
                    .with("job_directories", collected.jobDirectories())
                    .with("ccache_bytes", collected.ccacheBytes())
                    .with("mirror_gc", collected.mirrorGc());
        }
        store.appendEvent(event);
        LOG.debugf("disk guard: collection finished: %d worktree(s), %d job directory(ies), %d ccache byte(s), mirror gc %s",
                collected.worktrees(), collected.jobDirectories(), collected.ccacheBytes(), collected.mirrorGc());
        return collected;
    }

    private Collected prune() {
        List<Job> finished = removalOrder(store.jobsByState(Set.of(JobState.SUCCEEDED, JobState.FAILED)));

        int worktrees = 0;
        try {
            Set<String> present = new HashSet<>(mirror.listWorktrees());
            for (Job job : finished) {
                if (present.contains(job.jobId()) || job.worktreePath().isPresent()) {
                    worktrees += guarded(job, () -> removeWorktree(job)) ? 1 : 0;
                }
            }
        } catch (RuntimeException e) {
            LOG.warnf("disk guard: worktrees: %s", e.getClass().getSimpleName());
        }

        Set<String> keep = unprocessedResults(finished);
        int directories = 0;
        for (Job job : finished) {
            if (!keep.contains(job.jobId()) && Files.exists(jobDirectory(job.jobId()), LinkOption.NOFOLLOW_LINKS)) {
                directories += guarded(job, () -> removeJobDirectory(job)) ? 1 : 0;
            }
        }

        long ccache = 0;
        try {
            ccache = pruneCcache(config.home().resolve("ccache"), (long) config.limits().ccacheGb() * BYTES_PER_GB);
        } catch (RuntimeException e) {
            LOG.warnf("disk guard: ccache: %s", e.getClass().getSimpleName());
        }

        boolean gc = false;
        try {
            if (store.jobsByState(Set.of(JobState.RUNNING)).isEmpty()) {
                mirror.gc();
                gc = true;
            }
        } catch (RuntimeException e) {
            LOG.warnf("disk guard: mirror gc: %s", e.getClass().getSimpleName());
        }
        return new Collected(worktrees, directories, ccache, gc);
    }

    /** The {@code SUCCEEDED} jobs, oldest first, then the {@code FAILED} jobs, oldest first (the age is {@code finished_at}). */
    static List<Job> removalOrder(List<Job> jobs) {
        Comparator<Job> oldestFirst = Comparator.comparing((Job job) -> job.finishedAt().orElse(job.createdAt()))
                .thenComparing(Job::jobId);
        List<Job> sorted = new ArrayList<>();
        for (JobState state : List.of(JobState.SUCCEEDED, JobState.FAILED)) {
            sorted.addAll(jobs.stream().filter(job -> job.state() == state).sorted(oldestFirst).toList());
        }
        return sorted;
    }

    /** The {@code SUCCEEDED} {@code author} and {@code fix} jobs whose result the candidate has not been moved on from. */
    private Set<String> unprocessedResults(List<Job> finished) {
        Set<String> keep = new HashSet<>();
        for (Job job : finished) {
            if (job.state() != JobState.SUCCEEDED) {
                continue;
            }
            CandidateStatus waiting = switch (job.kind()) {
                case AUTHOR -> CandidateStatus.AUTHORING;
                case FIX -> CandidateStatus.FIXING;
                default -> null;
            };
            if (waiting != null
                    && store.candidate(job.bugId()).filter(c -> c.status() == waiting).isPresent()
                    && store.latestJob(job.bugId(), job.kind()).filter(l -> l.jobId().equals(job.jobId())).isPresent()) {
                keep.add(job.jobId());
            }
        }
        return keep;
    }

    private void removeWorktree(Job job) {
        mirror.removeWorktree(job.jobId());
        intake.delete(job.jobId());
        if (job.state() == JobState.FAILED && job.worktreePath().isPresent()) {
            store.run(Durability.NORMAL, writer -> writer.transitionJob(
                    job.jobId(), JobState.FAILED, JobPatch.to(JobState.FAILED).clearWorktreePath()));
        }
    }

    /** The intake ref goes first: a failure to delete it must leave the directory for the next collection. */
    private void removeJobDirectory(Job job) {
        if (job.kind() == JobKind.AUTHOR || job.kind() == JobKind.FIX) {
            intake.deleteMirrorRef(job.jobId());
        }
        try {
            SafeDelete.deleteTree(config.home(), jobDirectory(job.jobId()));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cannot delete the job directory", e);
        }
    }

    private Path jobDirectory(String jobId) {
        return config.home().resolve("jobs").resolve(jobId);
    }

    private static boolean guarded(Job job, Runnable work) {
        try {
            work.run();
            return true;
        } catch (RuntimeException e) {
            LOG.warnf("disk guard: job %s (%s): %s", job.jobId(), job.state(), e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Deletes the oldest files (by modification time) of {@code directory} until the files that remain add up to at
     * most {@code capBytes}. Symbolic links are never followed or counted.
     *
     * @return the number of bytes removed
     */
    static long pruneCcache(Path directory, long capBytes) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return 0;
        }
        record Cached(Path path, long size, FileTime modified) {}
        List<Cached> files = new ArrayList<>();
        try {
            Files.walkFileTree(directory, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile()) {
                        files.add(new Cached(file, attrs.size(), attrs.lastModifiedTime()));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("cannot read the ccache", e);
        }
        long total = files.stream().mapToLong(Cached::size).sum();
        files.sort(Comparator.comparing(Cached::modified).thenComparing(Cached::path));
        long removed = 0;
        for (Cached file : files) {
            if (total - removed <= capBytes) {
                break;
            }
            try {
                Files.deleteIfExists(file.path());
                removed += file.size();
            } catch (IOException e) {
                LOG.warnf("disk guard: cannot delete a ccache file: %s", e.getClass().getSimpleName());
            }
        }
        return removed;
    }
}
