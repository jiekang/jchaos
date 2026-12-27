package jchaos.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import jchaos.model.JobState;
import jchaos.store.Job;
import jchaos.store.ReadOnlyState;
import jchaos.store.StoreBeans;
import jchaos.store.StoreException;

/**
 * The text of {@code jchaosctl jobs}: the running and queued jobs and the most recent finished ones (architecture
 * 10.2). Reads only; it opens the database read-only and never writes (architecture 3.1).
 */
public final class JobsReport {

    /** How many finished jobs the listing shows. */
    public static final int RECENT_LIMIT = 10;

    private JobsReport() {}

    public static List<String> render(Path home) {
        Path database = home.resolve(StoreBeans.DATABASE_FILE);
        if (!Files.isRegularFile(database)) {
            return List.of("database: not created yet");
        }
        try (ReadOnlyState state = ReadOnlyState.open(database)) {
            List<Job> running = state.jobsByState(EnumSet.of(JobState.RUNNING));
            List<Job> queued = state.jobsByState(EnumSet.of(JobState.QUEUED, JobState.LOST, JobState.INTERRUPTED));
            List<Job> recent = state.jobsByState(EnumSet.of(JobState.SUCCEEDED, JobState.FAILED, JobState.CANCELLED))
                    .stream()
                    .sorted(Comparator.comparing(JobsReport::finishedOrCreated).reversed())
                    .limit(RECENT_LIMIT)
                    .toList();
            List<String> lines = new ArrayList<>();
            section(lines, "running", running);
            section(lines, "queued", queued);
            section(lines, "recent", recent);
            return lines;
        } catch (StoreException e) {
            return List.of("database: unreadable (" + e.getMessage() + ")");
        }
    }

    private static Instant finishedOrCreated(Job job) {
        return job.finishedAt().orElse(job.createdAt());
    }

    private static void section(List<String> lines, String title, List<Job> jobs) {
        lines.add(title + ": " + jobs.size());
        for (Job job : jobs) {
            lines.add("  " + line(job));
        }
    }

    static String line(Job job) {
        StringBuilder text = new StringBuilder()
                .append(job.jobId())
                .append(' ')
                .append(job.bugId())
                .append(' ')
                .append(job.kind().wire())
                .append(' ')
                .append(job.state().wire())
                .append(" attempt ")
                .append(job.attempt());
        job.notBefore().ifPresent(at -> {
            if (job.state() == JobState.QUEUED) {
                text.append(" not-before ").append(at);
            }
        });
        job.finishedAt().ifPresent(at -> text.append(" finished ").append(at));
        job.failureReason().ifPresent(reason -> text.append(" reason ").append(reason));
        return text.toString();
    }
}
