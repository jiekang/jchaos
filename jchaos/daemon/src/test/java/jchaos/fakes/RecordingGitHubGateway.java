package jchaos.fakes;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import jchaos.github.Conditional;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.MergeResult;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.PushResult;
import jchaos.github.RateLimit;
import jchaos.github.ReviewEvent;
import jchaos.github.ReviewSnapshot;
import jchaos.github.UpdateBranchResult;
import jchaos.github.WorkflowJob;
import jchaos.github.WorkflowRun;
import jchaos.github.Markers;

public class RecordingGitHubGateway implements GitHubGateway {

    private final AtomicInteger nextIssueNumber = new AtomicInteger(1);
    private final AtomicLong nextCommentId = new AtomicLong(100);
    private final Map<Integer, IssueSnapshot> issues = new LinkedHashMap<>();
    private final Map<Integer, List<CommentRecord>> comments = new HashMap<>();
    private final Set<String> repositoryLabels = new HashSet<>(Labels.ALL);
    private final List<IssueUpdateCall> issueUpdates = new ArrayList<>();
    private final List<SetIssueLabelsCall> labelUpdates = new ArrayList<>();

    public record CommentRecord(long id, String dedupeKey, String body) {}
    public record IssueUpdateCall(int number, IssueUpdate update) {}
    public record SetIssueLabelsCall(int number, Set<String> labels) {}

    public List<IssueUpdateCall> issueUpdates() {
        return Collections.unmodifiableList(issueUpdates);
    }

    public List<SetIssueLabelsCall> labelUpdates() {
        return Collections.unmodifiableList(labelUpdates);
    }

    public Map<Integer, IssueSnapshot> issues() {
        return Collections.unmodifiableMap(issues);
    }

    public Map<Integer, List<CommentRecord>> comments() {
        return Collections.unmodifiableMap(comments);
    }

    @Override
    public Conditional<List<IssueSnapshot>> backportIssues(Optional<Instant> since, Optional<String> etag) {
        return new Conditional<>(Optional.of(new ArrayList<>(issues.values())), Optional.empty());
    }

    @Override
    public Optional<IssueSnapshot> issue(int number) {
        return Optional.ofNullable(issues.get(number));
    }

    @Override
    public Optional<IssueSnapshot> findIssueByMarker(Markers.Marker marker) {
        for (IssueSnapshot issue : issues.values()) {
            if (issue.marker().isPresent() && issue.marker().get().equals(marker)) {
                return Optional.of(issue);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<IssueSnapshot> findIssueByTitle(String title) {
        for (IssueSnapshot issue : issues.values()) {
            if (issue.title().equals(title)) {
                return Optional.of(issue);
            }
        }
        return Optional.empty();
    }

    @Override
    public Conditional<List<PullSnapshot>> openBackportPulls(Optional<String> etag) {
        return new Conditional<>(Optional.of(List.of()), Optional.empty());
    }

    @Override
    public Optional<PullSnapshot> pull(int number) {
        return Optional.empty();
    }

    @Override
    public Optional<PullSnapshot> findPullByHead(String branch) {
        return Optional.empty();
    }

    @Override
    public List<ReviewSnapshot> reviews(int prNumber) {
        return List.of();
    }

    @Override
    public Conditional<List<WorkflowRun>> workflowRuns(String headSha, Optional<String> etag) {
        return new Conditional<>(Optional.of(List.of()), Optional.empty());
    }

    @Override
    public List<WorkflowJob> workflowJobs(long runId) {
        return List.of();
    }

    @Override
    public String jobLog(long jobId, int maxBytes) {
        return "";
    }

    @Override
    public Optional<String> remoteBranch(String name) {
        return Optional.empty();
    }

    @Override
    public Map<String, String> remoteBranches(String prefix) {
        return Map.of();
    }

    @Override
    public Optional<String> remoteTag(String name) {
        return Optional.empty();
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
    public Created<String> ensureLabel(OpContext ctx, String name) {
        boolean added = repositoryLabels.add(name);
        return new Created<>(name, added);
    }

    @Override
    public PushResult pushBranch(OpContext ctx, String branch, String sha, boolean allowFastForward) {
        return PushResult.PUSHED;
    }

    @Override
    public PushResult pushTag(OpContext ctx, String name) {
        return PushResult.PUSHED;
    }

    @Override
    public void deleteBranch(OpContext ctx, String branch) {}

    @Override
    public Created<PullSnapshot> ensurePull(
            OpContext ctx, Markers.Marker marker, String head, String title, String body) {
        return new Created<>(new PullSnapshot(1, title, body, head, "master", "sha", true, false, Optional.empty(), Set.of(), Instant.now()), true);
    }

    @Override
    public PullSnapshot updatePull(OpContext ctx, int number, Optional<String> title, Optional<String> body) {
        return new PullSnapshot(number, title.orElse("title"), body.orElse("body"), "branch", "master", "sha", true, false, Optional.empty(), Set.of(), Instant.now());
    }

    @Override
    public void closePull(OpContext ctx, int number, String reason) {}

    @Override
    public void setPullLabels(OpContext ctx, int number, Set<String> labels) {}

    @Override
    public Created<ReviewSnapshot> postReview(OpContext ctx, int prNumber, String headSha, ReviewEvent event, String body) {
        return new Created<>(new ReviewSnapshot(1, authenticatedLogin(), headSha, body), true);
    }

    @Override
    public MergeResult mergePull(
            OpContext ctx, int number, String expectedHeadSha, String commitTitle, String commitMessage) {
        return new MergeResult(MergeResult.Status.MERGED, Optional.of("merge-sha-123456789012345678901234567890123456"));
    }

    @Override
    public UpdateBranchResult updateBranch(OpContext ctx, int number, String expectedHeadSha) {
        return UpdateBranchResult.ACCEPTED;
    }
}
