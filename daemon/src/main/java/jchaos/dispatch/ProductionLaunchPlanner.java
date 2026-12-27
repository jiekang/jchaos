package jchaos.dispatch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import jchaos.config.JchaosConfig;
import jchaos.git.GitIdentity;
import jchaos.git.GitIdentityProvider;
import jchaos.git.MirrorManager;
import jchaos.git.WorktreeBase;
import jchaos.github.GitHubGateway;
import jchaos.github.WorkflowJob;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.pr.ResultProcessor;
import jchaos.publish.Templates;
import jchaos.release.ReleaseRecord;
import jchaos.release.ReleaseState;
import jchaos.release.Schedule;
import jchaos.release.ScheduledRelease;
import jchaos.result.JobContract;
import jchaos.result.JobInput;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CiAssessJob;
import jchaos.store.CiRun;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.LaunchRequest;
import jchaos.watch.CiEvidenceStore;
import org.jboss.logging.Logger;

/**
 * Plans every job kind (architecture 3.5.4, 5.3, 7.2, 7.3, 14.3): the {@code job.json} of the agent kinds, where the
 * workspace starts, the feedback files of a {@code fix}, and the version of a {@code release}. Stage mode dispatches
 * {@code triage} only, so it needs nothing else of this class.
 *
 * <p>The planner reads state only; it writes nothing. A job it cannot plan yet (no PR head on {@code origin}, no
 * feedback that applies, no release record) is answered with an empty result and stays {@code QUEUED}.
 *
 * <ul>
 *   <li>{@code triage}: a fresh workspace on the base branch tip and the candidate's upstream commit.
 *   <li>{@code author}: the {@code master} tip, branch {@code backport/<bug>-<slug>}.
 *   <li>{@code review}: detached at the head the review was queued for. {@code base_sha} is the {@code master} tip the
 *       diff is taken against, {@code test_targets} are those of the latest author or fix result.
 *   <li>{@code fix}: detached at the PR branch head. The feedback is derived from state: the latest review that asked
 *       for changes and was not answered by a later fix, the failed CI jobs of the head, and a merge conflict with
 *       {@code master}. In conflict mode {@code base_sha} is the {@code master} tip to merge in, otherwise the head.
 *   <li>{@code ci-assess}: detached at the PR head the job was queued for (the target in its fingerprint), with the
 *       three evidence files that {@link CiEvidenceStore#launchFiles} copies from the daemon-private area. No build, so
 *       {@code job.json} has no {@code build_jobs}; {@code base_sha} is the {@code master} tip.
 *   <li>{@code release}: detached at the recorded release branch commit, with {@code RELEASE_VERSION} and
 *       {@code RELEASE_DATE} of the schedule entry.
 * </ul>
 */
@ApplicationScoped
public class ProductionLaunchPlanner implements LaunchPlanner {

    private static final Logger LOG = Logger.getLogger(ProductionLaunchPlanner.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int EVENT_SCAN = 500;
    /** At most this many failed CI jobs go into {@code ci-failure.log}. */
    private static final int MAX_CI_JOBS = 3;
    /** The log bytes asked for per failed CI job. */
    private static final int CI_LOG_BYTES = 200 * 1024;
    /** The upstream commit of a {@code release} job input, which has no candidate: never written to a file. */
    private static final String NO_COMMIT = "0".repeat(40);

    private final JchaosConfig config;
    private final StateStore store;
    private final GitHubGateway gateway;
    private final MirrorManager mirror;
    private final ResultProcessor results;
    private final CiEvidenceStore evidence;
    private final int hostCores;
    /** The identity the agent of an {@code author} or {@code fix} job commits as ({@code git_identity} of {@code job.json}). */
    private final Supplier<GitIdentity> identities;

    @Inject
    public ProductionLaunchPlanner(
            JchaosConfig config,
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            ResultProcessor results,
            CiEvidenceStore evidence,
            GitIdentityProvider identities) {
        this(config, store, gateway, mirror, results, evidence, Runtime.getRuntime().availableProcessors(), identities::identity);
    }

    /** With {@link GitIdentity#DEFAULT} as the identity of every job. */
    public ProductionLaunchPlanner(
            JchaosConfig config,
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            ResultProcessor results,
            CiEvidenceStore evidence) {
        this(config, store, gateway, mirror, results, evidence, Runtime.getRuntime().availableProcessors());
    }

    ProductionLaunchPlanner(
            JchaosConfig config,
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            ResultProcessor results,
            CiEvidenceStore evidence,
            int hostCores) {
        this(config, store, gateway, mirror, results, evidence, hostCores, () -> GitIdentity.DEFAULT);
    }

    ProductionLaunchPlanner(
            JchaosConfig config,
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            ResultProcessor results,
            CiEvidenceStore evidence,
            int hostCores,
            Supplier<GitIdentity> identities) {
        this.identities = identities;
        this.config = config;
        this.store = store;
        this.gateway = gateway;
        this.mirror = mirror;
        this.results = results;
        this.evidence = evidence;
        this.hostCores = hostCores;
    }

    @Override
    public Optional<LaunchRequest> plan(Job job, Optional<Candidate> candidate) {
        if (candidate.isPresent() && candidate.get().status().isTerminal()) {
            return notYet(job, "the candidate is in terminal status " + candidate.get().status().wire());
        }
        return switch (job.kind()) {
            case TRIAGE -> candidate.map(c -> planTriage(job, c));
            case AUTHOR -> candidate.flatMap(c -> planAuthor(job, c));
            case REVIEW -> candidate.flatMap(c -> planReview(job, c));
            case FIX -> candidate.flatMap(c -> planFix(job, c));
            case CI_ASSESS -> candidate.flatMap(c -> planCiAssess(job, c));
            case RELEASE -> planRelease(job);
        };
    }

    // ---- triage

    private LaunchRequest planTriage(Job job, Candidate candidate) {
        return LaunchRequest.agent(inputOf(job, candidate), new WorktreeBase.BaseTip());
    }

    // ---- author

    private Optional<LaunchRequest> planAuthor(Job job, Candidate candidate) {
        Optional<String> tip = masterTip();
        if (tip.isEmpty()) {
            return notYet(job, "the base branch is not in the mirror");
        }
        JobInput input = inputOf(job, candidate).withBranch(results.branchFor(candidate), tip.get());
        return Optional.of(LaunchRequest.agent(input, new WorktreeBase.BaseTip()));
    }

    // ---- review

    private Optional<LaunchRequest> planReview(Job job, Candidate candidate) {
        if (candidate.prNumber().isEmpty() || candidate.branch().isEmpty()) {
            return notYet(job, "the candidate has no PR yet");
        }
        Optional<String> head = reviewHead(job, candidate);
        Optional<String> tip = masterTip();
        if (head.isEmpty() || tip.isEmpty()) {
            return notYet(job, "no head to review, or no base branch in the mirror");
        }
        JobInput input = inputOf(job, candidate)
                .withBranch(candidate.branch().get(), tip.get())
                .withPr(head.get(), candidate.prNumber().getAsInt())
                .withTestTargets(testTargetsOf(candidate.bugId()));
        return Optional.of(LaunchRequest.agent(input, new WorktreeBase.Detached(head.get())));
    }

    /** The head the review was queued for ({@code job_queued} of the job), else the head of the PR branch. */
    private Optional<String> reviewHead(Job job, Candidate candidate) {
        for (Event event : store.eventsOf(candidate.bugId(), EVENT_SCAN)) {
            if (EventTypes.JOB_QUEUED.equals(event.type()) && event.jobId().filter(job.jobId()::equals).isPresent()) {
                String head = detail(event).path("head_sha").asText("");
                if (!head.isBlank()) {
                    return Optional.of(head);
                }
            }
        }
        return gateway.remoteBranch(candidate.branch().get());
    }

    /** {@code tests.targets} of the newest {@code READY} author or fix result, empty if there is none. */
    private List<String> testTargetsOf(String bugId) {
        return store.jobsOf(bugId).stream()
                .filter(j -> j.kind() == JobKind.AUTHOR || j.kind() == JobKind.FIX)
                .filter(j -> j.state() == JobState.SUCCEEDED)
                .sorted(Comparator.comparing(ProductionLaunchPlanner::finishedOf, Comparator.reverseOrder()))
                .map(j -> resultOf(j).filter(r -> r.outcome() == Outcome.READY))
                .flatMap(Optional::stream)
                .findFirst()
                .flatMap(JobResult::tests)
                .map(JobResult.Tests::targets)
                .orElse(List.of());
    }

    // ---- fix

    private Optional<LaunchRequest> planFix(Job job, Candidate candidate) {
        if (candidate.prNumber().isEmpty() || candidate.branch().isEmpty()) {
            return notYet(job, "the candidate has no PR yet");
        }
        String branch = candidate.branch().get();
        int pr = candidate.prNumber().getAsInt();
        Optional<String> headOpt = gateway.remoteBranch(branch);
        Optional<String> tipOpt = masterTip();
        if (headOpt.isEmpty() || tipOpt.isEmpty()) {
            return notYet(job, "no PR branch on origin, or no base branch in the mirror");
        }
        String head = headOpt.get();
        String tip = tipOpt.get();

        Map<String, String> files = new LinkedHashMap<>();
        List<JobInput.Feedback> feedback = new ArrayList<>();
        reviewFeedback(candidate.bugId()).ifPresent(review -> {
            feedback.add(new JobInput.Feedback("review", review.file()));
            files.put(review.file(), review.content());
        });
        ciFeedback(pr, head).ifPresent(log -> {
            feedback.add(new JobInput.Feedback("ci", "ci-failure.log"));
            files.put("ci-failure.log", log);
        });
        ciAssessmentFeedback(candidate.bugId(), head).ifPresent(assessment -> {
            feedback.add(new JobInput.Feedback("ci-assessment", "ci-assessment.md"));
            files.put("ci-assessment.md", assessment);
        });
        boolean conflict = conflicts(head, tip);
        if (conflict) {
            feedback.add(new JobInput.Feedback("conflict", "conflict.txt"));
            files.put("conflict.txt", conflictText(tip));
        }
        if (feedback.isEmpty()) {
            return notYet(job, "no review, CI or conflict feedback applies to the head");
        }

        int retriggersLeft = Math.max(0, config.limits().maxCiRetriggers() - candidate.ciRetriggers());
        JobInput input = inputOf(job, candidate)
                .withBranch(branch, conflict ? tip : head)
                .withPr(head, pr)
                .withFix(retriggersLeft, feedback);
        return Optional.of(new LaunchRequest(input, new WorktreeBase.Detached(head), files, Optional.empty()));
    }

    private record ReviewFeedback(String file, String content) {}

    /**
     * The newest review that asked for changes, unless a fix finished after it (that fix answered it, and the review
     * of the new head decides what comes next).
     */
    private Optional<ReviewFeedback> reviewFeedback(String bugId) {
        Optional<Job> review = store.latestJob(bugId, JobKind.REVIEW).filter(j -> j.state() == JobState.SUCCEEDED);
        if (review.isEmpty()) {
            return Optional.empty();
        }
        Instant reviewed = finishedOf(review.get());
        boolean answered = store.jobsOf(bugId).stream()
                .anyMatch(j -> j.kind() == JobKind.FIX
                        && j.state() == JobState.SUCCEEDED
                        && finishedOf(j).isAfter(reviewed));
        if (answered) {
            return Optional.empty();
        }
        return resultOf(review.get())
                .filter(r -> r.outcome() == Outcome.REQUEST_CHANGES)
                .map(r -> new ReviewFeedback("review-" + review.get().jobId() + ".md", Templates.reviewBody(r)));
    }

    /**
     * The newest ci-assess result for this head, if no waiver was granted and no fix finished after it.
     */
    private Optional<String> ciAssessmentFeedback(String bugId, String head) {
        Optional<Job> assess = store.latestJob(bugId, JobKind.CI_ASSESS).filter(j -> j.state() == JobState.SUCCEEDED);
        if (assess.isEmpty()) {
            return Optional.empty();
        }
        Instant assessed = finishedOf(assess.get());
        boolean answered = store.jobsOf(bugId).stream()
                .anyMatch(j -> j.kind() == JobKind.FIX
                        && j.state() == JobState.SUCCEEDED
                        && finishedOf(j).isAfter(assessed));
        if (answered) {
            return Optional.empty();
        }
        Optional<CiAssessJob.Target> target = CiAssessJob.targetOf(assess.get());
        if (target.isEmpty() || !target.get().headSha().equals(head)) {
            return Optional.empty();
        }
        return resultOf(assess.get()).map(Templates::ciAssessmentBody);
    }

    /** {@code ci-failure.log}: the logs of the first failed jobs of the completed, unsuccessful run of {@code head}. */
    private Optional<String> ciFeedback(int pr, String head) {
        Optional<CiRun> run = store.ciRun(pr, head)
                .filter(r -> "completed".equalsIgnoreCase(r.status().orElse("")))
                .filter(r -> !"success".equalsIgnoreCase(r.conclusion().orElse("")));
        if (run.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder log = new StringBuilder();
        log.append("CI run ").append(run.get().runId().isPresent() ? run.get().runId().getAsLong() : 0)
                .append(" of PR #").append(pr).append(" at ").append(head).append(" concluded ")
                .append(run.get().conclusion().orElse("without a conclusion")).append(".\n");
        if (run.get().runId().isPresent()) {
            List<WorkflowJob> failed = gateway.workflowJobs(run.get().runId().getAsLong()).stream()
                    .filter(WorkflowJob::completed)
                    .filter(j -> !j.succeeded() && !j.conclusion().filter("skipped"::equals).isPresent())
                    .limit(MAX_CI_JOBS)
                    .toList();
            for (WorkflowJob failedJob : failed) {
                log.append("\n=== ").append(failedJob.name()).append(" (")
                        .append(failedJob.conclusion().orElse("no conclusion")).append(") ===\n")
                        .append(gateway.jobLog(failedJob.jobId(), CI_LOG_BYTES)).append('\n');
            }
        }
        return Optional.of(log.toString());
    }

    /** Whether {@code master} has moved past the head in a way that does not merge cleanly. */
    private boolean conflicts(String head, String tip) {
        return mirror.exists(head) && mirror.exists(tip) && !mirror.isAncestor(tip, head) && !mirror.checkCleanMerge(head, tip);
    }

    private static String conflictText(String tip) {
        return "The pull request branch does not merge cleanly onto the base branch.\n"
                + "Base branch tip to merge in: " + tip + "\n";
    }

    // ---- ci-assess

    private static final List<JobInput.Feedback> CI_ASSESS_FEEDBACK = List.of(
            new JobInput.Feedback("ci", CiEvidenceStore.FAILURE_LOG),
            new JobInput.Feedback("ci", CiEvidenceStore.RUN_JSON),
            new JobInput.Feedback("ci", CiEvidenceStore.HISTORY_JSON));

    /**
     * The assessment of the run the job was queued for (its fingerprint), at the PR head of that run. The job waits
     * ({@code QUEUED}) while the candidate has no such PR, the recorded CI run is not that run, the private evidence is
     * not complete or the mirror has no base branch. The daemon-private evidence is the only source of the three files.
     */
    private Optional<LaunchRequest> planCiAssess(Job job, Candidate candidate) {
        Optional<CiAssessJob.Target> target = CiAssessJob.targetOf(job);
        if (target.isEmpty()) {
            return notYet(job, "the job fingerprint is not a PR number, head SHA and run id");
        }
        CiAssessJob.Target assessed = target.get();
        if (candidate.branch().isEmpty() || candidate.prNumber().isEmpty()
                || candidate.prNumber().getAsInt() != assessed.prNumber()) {
            return notYet(job, "the candidate has no such PR");
        }
        boolean recorded = store.ciRun(assessed.prNumber(), assessed.headSha())
                .filter(r -> r.runId().isPresent() && r.runId().getAsLong() == assessed.runId())
                .isPresent();
        Optional<String> tip = masterTip();
        Optional<Map<String, String>> files =
                evidence.launchFiles(assessed.prNumber(), assessed.headSha(), assessed.runId());
        if (!recorded || tip.isEmpty() || files.isEmpty()) {
            return notYet(job, "no recorded CI run, no private evidence, or no base branch in the mirror");
        }
        JobInput input = inputOf(job, candidate)
                .withBranch(candidate.branch().get(), tip.get())
                .withPr(assessed.headSha(), assessed.prNumber())
                .withCiRun(assessed.runId(), CI_ASSESS_FEEDBACK);
        return Optional.of(new LaunchRequest(input, new WorktreeBase.Detached(assessed.headSha()), files.get(), Optional.empty()));
    }

    // ---- release

    private Optional<LaunchRequest> planRelease(Job job) {
        String tag = job.bugId();
        Optional<ScheduledRelease> entry = Schedule.of(
                        config.release().schedule(), config.repo().tagPrefix().orElse(""), config.scan().since())
                .entries().stream().filter(e -> e.tag().equals(tag)).findFirst();
        Optional<ReleaseRecord> record = releaseRecord(tag)
                .filter(r -> r.state() == ReleaseState.CUT || r.state() == ReleaseState.VERIFYING)
                .filter(r -> r.baseSha() != null && !r.baseSha().isBlank());
        if (entry.isEmpty() || record.isEmpty()) {
            return notYet(job, "no schedule entry or no release in progress for the tag");
        }
        int timeoutMin = (int) JchaosConfig.timeoutOf(config.timeout(), JobKind.RELEASE).toMinutes();
        JobInput input = JobInput.of(
                job.jobId(),
                JobKind.RELEASE,
                tag,
                job.attempt(),
                JchaosConfig.effectiveBuildJobs(config.limits(), hostCores),
                timeoutMin,
                NO_COMMIT);
        LaunchRequest.ReleaseVersion version =
                new LaunchRequest.ReleaseVersion(entry.get().version(), entry.get().date().toString());
        return Optional.of(new LaunchRequest(
                input, new WorktreeBase.Detached(record.get().baseSha()), Map.of(), Optional.of(version)));
    }

    private Optional<ReleaseRecord> releaseRecord(String tag) {
        return store.syncState(SyncKeys.release(tag)).flatMap(json -> {
            try {
                return Optional.of(JSON.readValue(json, ReleaseRecord.class));
            } catch (JsonProcessingException e) {
                LOG.warnf("the release record of %s is not readable", tag);
                return Optional.empty();
            }
        });
    }

    // ---- shared

    private JobInput inputOf(Job job, Candidate candidate) {
        JobInput input = JobInput.of(
                job.jobId(),
                job.kind(),
                job.bugId(),
                job.attempt(),
                JchaosConfig.effectiveBuildJobs(config.limits(), hostCores),
                (int) JchaosConfig.timeoutOf(config.timeout(), job.kind()).toMinutes(),
                candidate.upstreamCommit());
        // Only the kinds whose commits are harvested need an identity; the others make no commit.
        if (job.kind() == JobKind.AUTHOR || job.kind() == JobKind.FIX) {
            return input.withGitIdentity(identities.get());
        }
        return input;
    }

    private Optional<String> masterTip() {
        return mirror.resolve(mirror.originBase());
    }

    private static Instant finishedOf(Job job) {
        return job.finishedAt().orElse(job.createdAt());
    }

    private static Optional<JobResult> resultOf(Job job) {
        return job.resultJson().flatMap(json -> {
            try {
                return Optional.of(JobContract.parseResult(json));
            } catch (RuntimeException e) {
                return Optional.empty();
            }
        });
    }

    private static JsonNode detail(Event event) {
        try {
            return JSON.readTree(event.detailJson().orElse("{}"));
        } catch (JsonProcessingException e) {
            return JSON.createObjectNode();
        }
    }

    private static Optional<LaunchRequest> notYet(Job job, String reason) {
        LOG.debugf("job %s (%s) cannot be planned yet: %s", job.jobId(), job.kind().wire(), reason);
        return Optional.empty();
    }
}
