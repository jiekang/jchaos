package jchaos.fakes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import jchaos.github.Comparison;
import jchaos.github.Conditional;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.Markers;
import jchaos.github.MergeResult;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.PushResult;
import jchaos.github.RateLimit;
import jchaos.github.ReviewEvent;
import jchaos.github.ReviewSnapshot;
import jchaos.github.RerunResult;
import jchaos.github.UpdateBranchResult;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;

public class RecordingGitHubGateway implements GitHubGateway {

    private final AtomicInteger nextIssueNumber = new AtomicInteger(1);
    private final AtomicLong nextCommentId = new AtomicLong(100);
    private final Map<Integer, IssueSnapshot> issues = new LinkedHashMap<>();
    private final Map<Integer, List<CommentRecord>> comments = new HashMap<>();
    private final Set<String> repositoryLabels = new HashSet<>(Labels.ALL);
    private final List<IssueUpdateCall> issueUpdates = new ArrayList<>();
    private final List<SetIssueLabelsCall> labelUpdates = new ArrayList<>();
    private final List<SetPullLabelsCall> pullLabelUpdates = new ArrayList<>();
    private final Map<Integer, PullSnapshot> pulls = new LinkedHashMap<>();
    private final Map<Integer, List<ReviewSnapshot>> reviewsByPull = new HashMap<>();

    public final Map<String, List<WorkflowRun>> workflowRunsMap = new HashMap<>();
    public final Map<Long, List<WorkflowJob>> workflowJobsMap = new HashMap<>();
    public final Map<Long, String> jobLogsMap = new HashMap<>();
    public final List<WorkflowRun> completedRuns = new ArrayList<>();
    public final Map<String, Comparison> comparisons = new HashMap<>();
    public final Map<String, String> remoteBranchesMap = new HashMap<>();
    public final Map<Integer, UpdateBranchResult> updateBranchResults = new HashMap<>();
    public final List<String> pushedBranches = new ArrayList<>();
    public final List<String> deletedBranches = new ArrayList<>();
    public final List<Long> rerunRuns = new ArrayList<>();
    public RerunResult rerunResult = RerunResult.ACCEPTED;
    public final Set<String> pushedTags = new HashSet<>();
    public final Map<String, String> remoteTagsMap = new HashMap<>();
    public final List<Integer> closedPulls = new ArrayList<>();
    public final Map<Integer, String> closeReasons = new HashMap<>();
    public final List<ReviewSnapshot> postedReviews = new ArrayList<>();
    public final List<String> mergedPulls = new ArrayList<>();
    /** Creates the merge commit of a PR from its head SHA and its commit title; without it the merge commit is an invented SHA. */
    public BiFunction<String, String, String> mergeCommitFactory;

    public record CommentRecord(long id, String dedupeKey, String body) {}
    public record IssueUpdateCall(int number, IssueUpdate update) {}
    public record SetIssueLabelsCall(int number, Set<String> labels) {}
    public record SetPullLabelsCall(int number, Set<String> labels) {}

    public List<IssueUpdateCall> issueUpdates() {
        return Collections.unmodifiableList(issueUpdates);
    }

    public List<SetIssueLabelsCall> labelUpdates() {
        return Collections.unmodifiableList(labelUpdates);
    }

    public List<SetPullLabelsCall> pullLabelUpdates() {
        return Collections.unmodifiableList(pullLabelUpdates);
    }

    public Map<Integer, List<CommentRecord>> comments() {
        return Collections.unmodifiableMap(comments);
    }

    public Map<Integer, IssueSnapshot> issues() {
        return Collections.unmodifiableMap(issues);
    }

    public Map<Integer, PullSnapshot> pulls() {
        return Collections.unmodifiableMap(pulls);
    }

    /** Puts an issue that exists on GitHub already (a test seeds the world a crashed daemon left behind). */
    public void seedIssue(IssueSnapshot issue) {
        issues.put(issue.number(), issue);
        nextIssueNumber.accumulateAndGet(issue.number() + 1, Math::max);
    }

    /** Puts a pull request that exists on GitHub already. */
    public void seedPull(PullSnapshot pull) {
        pulls.put(pull.number(), pull);
        nextIssueNumber.accumulateAndGet(pull.number() + 1, Math::max);
    }

    /** Puts a review that exists on GitHub already, for example one posted by a daemon that crashed afterwards. */
    public void seedReview(int prNumber, ReviewSnapshot review) {
        reviewsByPull.computeIfAbsent(prNumber, k -> new ArrayList<>()).add(review);
    }

    @Override
    public Optional<IssueSnapshot> issue(int number) {
        return Optional.ofNullable(issues.get(number));
    }

    @Override
    public Conditional<List<IssueSnapshot>> backportIssues(Optional<Instant> since, Optional<String> etag) {
        List<IssueSnapshot> list = issues.values().stream()
                .filter(i -> i.labels().contains(Labels.BACKPORT))
                .filter(i -> since.isEmpty() || !i.updatedAt().isBefore(since.get()))
                .toList();
        return new Conditional<>(Optional.of(list), Optional.of("etag-all"));
    }

    @Override
    public Optional<IssueSnapshot> findIssueByMarker(Markers.Marker marker) {
        String rendered = Markers.render(marker);
        return issues.values().stream()
                .filter(i -> i.body().contains(rendered))
                .findFirst();
    }

    @Override
    public Optional<IssueSnapshot> findIssueByTitle(String title) {
        return issues.values().stream()
                .filter(i -> i.title().equals(title))
                .findFirst();
    }

    @Override
    public Conditional<List<PullSnapshot>> openBackportPulls(Optional<String> etag) {
        List<PullSnapshot> openPulls = pulls.values().stream().filter(PullSnapshot::open).toList();
        return new Conditional<>(Optional.of(openPulls), Optional.empty());
    }

    @Override
    public Optional<PullSnapshot> pull(int number) {
        return Optional.ofNullable(pulls.get(number));
    }

    @Override
    public Optional<PullSnapshot> findPullByHead(String branch) {
        return pulls.values().stream()
                .filter(p -> p.headRef().equals(branch))
                .findFirst();
    }

    @Override
    public List<ReviewSnapshot> reviews(int prNumber) {
        return List.copyOf(reviewsByPull.getOrDefault(prNumber, List.of()));
    }

    public final Map<String, String> workflowRunsEtagMap = new HashMap<>();

    @Override
    public Conditional<List<WorkflowRun>> workflowRuns(String headSha, Optional<String> etag) {
        List<WorkflowRun> runs = workflowRunsMap.getOrDefault(headSha, List.of());
        String currentEtag = workflowRunsEtagMap.containsKey(headSha)
                ? workflowRunsEtagMap.get(headSha)
                : "etag-runs-" + headSha + "-" + runs.hashCode();
        if (etag.isPresent() && etag.get().equals(currentEtag)) {
            return new Conditional<>(Optional.empty(), etag);
        }
        return new Conditional<>(Optional.of(runs), Optional.of(currentEtag));
    }

    @Override
    public List<WorkflowJob> workflowJobs(long runId) {
        return workflowJobsMap.getOrDefault(runId, List.of());
    }

    @Override
    public String jobLog(long jobId, int maxBytes) {
        return jobLogsMap.getOrDefault(jobId, "");
    }

    @Override
    public String jobLogFull(long jobId) {
        return jobLogsMap.getOrDefault(jobId, "");
    }

    @Override
    public String jobLogTail(long jobId, int maxBytes) {
        String log = jobLogsMap.getOrDefault(jobId, "");
        return log.length() <= maxBytes ? log : log.substring(log.length() - maxBytes);
    }

    @Override
    public List<WorkflowRun> completedWorkflowRuns(int limit) {
        return completedRuns.stream().limit(limit).toList();
    }

    @Override
    public Optional<Comparison> compare(String base, String head) {
        return Optional.ofNullable(comparisons.get(base + "..." + head));
    }

    @Override
    public Optional<String> remoteBranch(String name) {
        return Optional.ofNullable(remoteBranchesMap.get(name));
    }

    @Override
    public Map<String, String> remoteBranches(String prefix) {
        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : remoteBranchesMap.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(result);
    }

    @Override
    public Optional<String> remoteTag(String name) {
        return Optional.ofNullable(remoteTagsMap.get(name));
    }

    @Override
    public String authenticatedLogin() {
        return "jchaos-bot";
    }

    @Override
    public RateLimit rateLimit() {
        return new RateLimit(5000, 4999, Instant.now().plusSeconds(3600));
    }

    @Override
    public Set<String> labels() {
        return Collections.unmodifiableSet(repositoryLabels);
    }

    public void removeLabel(String name) {
        repositoryLabels.remove(name);
    }

    @Override
    public Optional<String> tokenScopes() {
        return Optional.of("repo, workflow");
    }

    /** What {@link #installationPermissions()} reports; empty (a personal access token) unless a test sets it. */
    public Optional<Map<String, String>> installationPermissions = Optional.empty();
    /** What {@link #installationRepositorySelection()} reports; empty (a personal access token) unless a test sets it. */
    public Optional<String> installationRepositorySelection = Optional.empty();

    @Override
    public Optional<Map<String, String>> installationPermissions() {
        return installationPermissions;
    }

    @Override
    public Optional<String> installationRepositorySelection() {
        return installationRepositorySelection;
    }

    @Override
    public Instant serverTime() {
        return Instant.now();
    }

    @Override
    public Created<IssueSnapshot> ensureIssue(
            OpContext ctx, Markers.Marker marker, String title, String body, Set<String> labels) {
        Optional<IssueSnapshot> existing = findIssueByMarker(marker);
        if (existing.isPresent()) {
            return new Created<>(existing.get(), false);
        }
        int num = nextIssueNumber.getAndIncrement();
        String fullBody = body.contains(Markers.render(marker)) ? body : body + "\n\n" + Markers.render(marker);
        IssueSnapshot snapshot = new IssueSnapshot(num, title, fullBody, true, labels, Instant.now());
        issues.put(num, snapshot);
        return new Created<>(snapshot, true);
    }

    @Override
    public Created<IssueSnapshot> ensureIssueByTitle(OpContext ctx, String title, String body, Set<String> labels) {
        Optional<IssueSnapshot> existing = findIssueByTitle(title);
        if (existing.isPresent()) {
            return new Created<>(existing.get(), false);
        }
        int num = nextIssueNumber.getAndIncrement();
        IssueSnapshot snapshot = new IssueSnapshot(num, title, body, true, labels, Instant.now());
        issues.put(num, snapshot);
        return new Created<>(snapshot, true);
    }

    @Override
    public IssueSnapshot updateIssue(OpContext ctx, int number, IssueUpdate update) {
        issueUpdates.add(new IssueUpdateCall(number, update));
        IssueSnapshot current = issues.get(number);
        if (current == null) {
            current = new IssueSnapshot(number, "Issue " + number, "", true, Set.of(), Instant.now());
        }
        String newTitle = update.title().orElse(current.title());
        String newBody = update.body().orElse(current.body());
        boolean newOpen = update.state().map(s -> s == IssueUpdate.State.OPEN).orElse(current.open());
        IssueSnapshot updated = new IssueSnapshot(number, newTitle, newBody, newOpen, current.labels(), Instant.now());
        issues.put(number, updated);
        return updated;
    }

    @Override
    public Created<Long> ensureComment(OpContext ctx, int number, String dedupeKey, String body) {
        List<CommentRecord> list = comments.computeIfAbsent(number, k -> new ArrayList<>());
        for (CommentRecord record : list) {
            if (record.dedupeKey().equals(dedupeKey)) {
                return new Created<>(record.id(), false);
            }
        }
        long id = nextCommentId.getAndIncrement();
        list.add(new CommentRecord(id, dedupeKey, body));
        return new Created<>(id, true);
    }

    @Override
    public void setIssueLabels(OpContext ctx, int number, Set<String> labels) {
        Labels.requireSystemOwned(labels);
        labelUpdates.add(new SetIssueLabelsCall(number, labels));
        IssueSnapshot current = issues.get(number);
        if (current != null) {
            issues.put(number, new IssueSnapshot(number, current.title(), current.body(), current.open(), labels, Instant.now()));
        }
    }

    @Override
    public void setControlPaused(OpContext ctx, int number, boolean paused) {
        IssueSnapshot current = issues.get(number);
        if (current != null) {
            Set<String> labels = new java.util.LinkedHashSet<>(current.labels());
            if (paused) {
                labels.add(Labels.JCHAOS_PAUSED);
            } else {
                labels.remove(Labels.JCHAOS_PAUSED);
            }
            issues.put(number, new IssueSnapshot(number, current.title(), current.body(), current.open(), labels, Instant.now()));
        }
    }

    @Override
    public Created<String> ensureLabel(OpContext ctx, String name) {
        boolean added = repositoryLabels.add(name);
        return new Created<>(name, added);
    }

    @Override
    public PushResult pushBranch(OpContext ctx, String branch, String sha, boolean allowFastForward) {
        String remote = remoteBranchesMap.get(branch);
        if (remote != null && remote.equals(sha)) {
            return PushResult.ALREADY_PRESENT;
        }
        if (remote != null && !allowFastForward) {
            return PushResult.REMOTE_DIFFERS;
        }
        pushedBranches.add(branch);
        remoteBranchesMap.put(branch, sha);
        return PushResult.PUSHED;
    }

    @Override
    public PushResult pushTag(OpContext ctx, String name) {
        pushedTags.add(name);
        remoteTagsMap.put(name, name);
        return PushResult.PUSHED;
    }

    @Override
    public void deleteBranch(OpContext ctx, String branch) {
        deletedBranches.add(branch);
        remoteBranchesMap.remove(branch);
    }

    @Override
    public Created<PullSnapshot> ensurePull(
            OpContext ctx, Markers.Marker marker, String head, String title, String body) {
        Optional<PullSnapshot> existing = findPullByHead(head);
        if (existing.isPresent()) {
            return new Created<>(existing.get(), false);
        }
        int num = nextIssueNumber.getAndIncrement();
        String headSha = remoteBranchesMap.getOrDefault(head, "head-sha");
        PullSnapshot snap = new PullSnapshot(
                num,
                title,
                body,
                head,
                headSha,
                "master",
                true,
                false,
                Optional.empty(),
                Set.of(),
                Instant.now());
        pulls.put(num, snap);
        return new Created<>(snap, true);
    }

    @Override
    public PullSnapshot updatePull(OpContext ctx, int number, Optional<String> title, Optional<String> body) {
        PullSnapshot current = pulls.get(number);
        if (current == null) {
            current = new PullSnapshot(number, title.orElse("title"), body.orElse("body"), "branch", "sha", "master", true, false, Optional.empty(), Set.of(), Instant.now());
        } else {
            current = new PullSnapshot(number, title.orElse(current.title()), body.orElse(current.body()), current.headRef(), current.headSha(), current.baseRef(), current.open(), current.merged(), current.mergeCommitSha(), current.labels(), Instant.now());
        }
        pulls.put(number, current);
        return current;
    }

    @Override
    public void closePull(OpContext ctx, int number, String reason) {
        closedPulls.add(number);
        closeReasons.put(number, reason);
        PullSnapshot current = pulls.get(number);
        if (current != null) {
            pulls.put(number, new PullSnapshot(number, current.title(), current.body(), current.headRef(), current.headSha(), current.baseRef(), false, current.merged(), current.mergeCommitSha(), current.labels(), Instant.now()));
        }
    }

    @Override
    public void setPullLabels(OpContext ctx, int number, Set<String> labels) {
        Labels.requireSystemOwned(labels);
        pullLabelUpdates.add(new SetPullLabelsCall(number, labels));
        PullSnapshot current = pulls.get(number);
        if (current != null) {
            Set<String> target = new LinkedHashSet<>();
            for (String label : current.labels()) {
                if (!Labels.isSystemOwned(label)) {
                    target.add(label);
                }
            }
            target.addAll(labels);
            pulls.put(number, new PullSnapshot(number, current.title(), current.body(), current.headRef(), current.headSha(), current.baseRef(), current.open(), current.merged(), current.mergeCommitSha(), target, Instant.now()));
        }
    }

    @Override
    public Created<ReviewSnapshot> postReview(OpContext ctx, int prNumber, String headSha, ReviewEvent event, String body) {
        for (ReviewSnapshot existing : reviews(prNumber)) {
            if (existing.commitSha().equals(headSha) && existing.authorLogin().equals(authenticatedLogin())) {
                return new Created<>(existing, false);
            }
        }
        ReviewSnapshot snap = new ReviewSnapshot(nextCommentId.getAndIncrement(), authenticatedLogin(), headSha, body);
        postedReviews.add(snap);
        seedReview(prNumber, snap);
        return new Created<>(snap, true);
    }

    @Override
    public MergeResult mergePull(
            OpContext ctx, int number, String expectedHeadSha, String commitTitle, String commitMessage) {
        mergedPulls.add(String.valueOf(number));
        String mergeCommit = mergeCommitFactory == null
                ? "merge-sha-123456789012345678901234567890123456"
                : mergeCommitFactory.apply(expectedHeadSha, commitTitle);
        return new MergeResult(MergeResult.Status.MERGED, Optional.of(mergeCommit));
    }

    @Override
    public UpdateBranchResult updateBranch(OpContext ctx, int number, String expectedHeadSha) {
        return updateBranchResults.getOrDefault(number, UpdateBranchResult.ACCEPTED);
    }

    @Override
    public RerunResult rerunFailedJobs(OpContext ctx, long runId) {
        rerunRuns.add(runId);
        return rerunResult;
    }
}
