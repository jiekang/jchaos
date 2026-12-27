package jchaos.e2e.recovery;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.github.Created;
import jchaos.github.IssueSnapshot;
import jchaos.github.IssueUpdate;
import jchaos.github.Markers;
import jchaos.github.MergeResult;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.github.PushResult;
import jchaos.github.ReviewEvent;
import jchaos.github.ReviewSnapshot;
import jchaos.github.UpdateBranchResult;
import jchaos.store.Intent;
import jchaos.store.StateStore;

/**
 * The fake GitHub of the kill-and-restart tests: a {@link RecordingGitHubGateway} that survives the daemon and kills the
 * daemon at a chosen call that writes to GitHub.
 *
 * <p>Every call that writes (the {@code ensure*}, {@code update*}, {@code push*}, {@code set*}, {@code post*},
 * {@code merge*}, {@code close*}, {@code delete*} methods) is a <em>boundary</em>, numbered from 1 since the last
 * {@link #arm}. A kill {@link Phase#BEFORE} the call leaves GitHub as it was, a kill {@link Phase#AFTER} the call leaves
 * the effect on GitHub and the daemon without the knowledge that it happened: the two ways a request can be lost.
 *
 * <p>Three behaviours that the base fake does not have and that the real Gateway and GitHub have are added, because a
 * restarted daemon relies on them:
 * <ul>
 *   <li>a merged pull request stays merged (a second merge returns the first merge commit), and a push to the head
 *       branch moves the head of its pull request;
 *   <li>a tag names the commit it points to (the base commit of the release), not itself;
 *   <li>every call is wrapped in the intent-first protocol of the real Gateway ({@link Intent}): the {@code intent}
 *       event is written before the call, the {@code intent_done} event after it. A kill {@code BEFORE} falls between
 *       them and the call, a kill {@code AFTER} leaves the intent open, which is what the recovery pass reads.
 * </ul>
 */
public final class CrashingGateway extends RecordingGitHubGateway {

    /** Where the kill falls relative to the call that is the boundary. */
    public enum Phase {
        BEFORE,
        AFTER
    }

    /** A call number and the phase of the kill. */
    public record CrashPoint(int call, Phase phase) {
        @Override
        public String toString() {
            return phase + " write call #" + call;
        }
    }

    private final boolean trackEffects;
    private final List<Integer> effectiveCalls = new ArrayList<>();
    private final Map<Integer, String> effectiveNames = new HashMap<>();
    private Supplier<StateStore> store;
    private String tagTarget;
    private int calls;
    private CrashPoint armed;
    private int totalCalls;

    /** @param trackEffects whether to record which calls changed GitHub (the reference run needs it) */
    public CrashingGateway(boolean trackEffects) {
        this.trackEffects = trackEffects;
    }

    /**
     * Makes the calls follow the intent-first protocol in the store of the running daemon (it is another store after
     * every restart, hence the supplier) and makes tags point at {@code tagTarget}.
     */
    public void followIntentProtocol(Supplier<StateStore> store, String tagTarget) {
        this.store = store;
        this.tagTarget = tagTarget;
    }

    /** Forgets the calls that seeded the world: the numbering of the run starts here. */
    public void startCounting() {
        calls = 0;
        totalCalls = 0;
        armed = null;
        effectiveCalls.clear();
    }

    /** The next kill, counted from now: the daemon restarted, so the numbering starts again. */
    public void arm(CrashPoint point) {
        calls = 0;
        armed = point;
    }

    public void disarm() {
        armed = null;
    }

    /** Calls that wrote since the last {@link #arm} (or since the start). */
    public int calls() {
        return calls;
    }

    /** Calls that wrote in all, restarts included. */
    public int totalCalls() {
        return totalCalls;
    }

    /** The numbers of the calls that changed something on GitHub (only with {@code trackEffects}). */
    public List<Integer> effectiveCalls() {
        return List.copyOf(effectiveCalls);
    }

    /** The name of the call that changed GitHub, by number, for the name of the kill point. */
    public String describe(int call) {
        return effectiveNames.getOrDefault(call, "?");
    }

    private <T> T boundary(String name, OpContext ctx, String action, String target, Supplier<T> call) {
        int number = ++calls;
        totalCalls++;
        CrashPoint point = armed != null && armed.call() == number ? armed : null;
        Intent intent = store == null ? null : Intent.begin(store.get(), action, target, ctx.bugId(), ctx.jobId());
        if (point != null && point.phase() == Phase.BEFORE) {
            armed = null;
            throw new SimulatedCrash(point.toString());
        }
        String before = trackEffects ? fingerprint() : null;
        T result = call.get();
        if (trackEffects && !before.equals(fingerprint())) {
            effectiveCalls.add(number);
            effectiveNames.put(number, name);
        }
        if (point != null) {
            armed = null;
            throw new SimulatedCrash(point.toString());
        }
        if (intent != null) {
            intent.done("done");
        }
        return result;
    }

    /** Everything that a call can change on the fake GitHub. */
    public String fingerprint() {
        return issues() + "|" + pulls() + "|" + comments() + "|" + new TreeMap<>(remoteBranchesMap) + "|"
                + new TreeMap<>(remoteTagsMap) + "|" + postedReviews + "|" + mergedPulls + "|" + closedPulls + "|"
                + new TreeSet<>(labels());
    }

    // ---- the calls that write

    @Override
    public Created<IssueSnapshot> ensureIssue(
            OpContext ctx, Markers.Marker marker, String title, String body, Set<String> labels) {
        return boundary("ensureIssue", ctx, "ensure_issue", Markers.render(marker),
                () -> super.ensureIssue(ctx, marker, title, body, labels));
    }

    @Override
    public Created<IssueSnapshot> ensureIssueByTitle(OpContext ctx, String title, String body, Set<String> labels) {
        return boundary("ensureIssueByTitle", ctx, "ensure_issue", title,
                () -> super.ensureIssueByTitle(ctx, title, body, labels));
    }

    @Override
    public IssueSnapshot updateIssue(OpContext ctx, int number, IssueUpdate update) {
        return boundary("updateIssue", ctx, "update_issue", String.valueOf(number),
                () -> super.updateIssue(ctx, number, update));
    }

    @Override
    public Created<Long> ensureComment(OpContext ctx, int number, String dedupeKey, String body) {
        return boundary("ensureComment", ctx, "ensure_comment", number + ":" + dedupeKey,
                () -> super.ensureComment(ctx, number, dedupeKey, body));
    }

    @Override
    public void setIssueLabels(OpContext ctx, int number, Set<String> labels) {
        boundary("setIssueLabels", ctx, "set_issue_labels", String.valueOf(number), () -> {
            super.setIssueLabels(ctx, number, labels);
            return null;
        });
    }

    @Override
    public Created<String> ensureLabel(OpContext ctx, String name) {
        return boundary("ensureLabel", ctx, "ensure_label", name, () -> super.ensureLabel(ctx, name));
    }

    @Override
    public PushResult pushBranch(OpContext ctx, String branch, String sha, boolean allowFastForward) {
        return boundary("pushBranch", ctx, "push_branch", branch + ":" + sha, () -> {
            PushResult result = super.pushBranch(ctx, branch, sha, allowFastForward);
            if (result == PushResult.PUSHED) {
                pulls().values().stream()
                        .filter(p -> p.open() && p.headRef().equals(branch))
                        .toList()
                        .forEach(p -> seedPull(new PullSnapshot(
                                p.number(), p.title(), p.body(), p.headRef(), sha, p.baseRef(), p.open(), p.merged(),
                                p.mergeCommitSha(), p.labels(), p.updatedAt())));
            }
            return result;
        });
    }

    @Override
    public PushResult pushTag(OpContext ctx, String name) {
        return boundary("pushTag", ctx, "push_tag", name, () -> {
            PushResult result = super.pushTag(ctx, name);
            if (tagTarget != null) {
                remoteTagsMap.put(name, tagTarget);
            }
            return result;
        });
    }

    @Override
    public void deleteBranch(OpContext ctx, String branch) {
        boundary("deleteBranch", ctx, "delete_branch", branch, () -> {
            super.deleteBranch(ctx, branch);
            return null;
        });
    }

    @Override
    public Created<PullSnapshot> ensurePull(
            OpContext ctx, Markers.Marker marker, String head, String title, String body) {
        return boundary("ensurePull", ctx, "ensure_pull", head, () -> super.ensurePull(ctx, marker, head, title, body));
    }

    @Override
    public PullSnapshot updatePull(OpContext ctx, int number, Optional<String> title, Optional<String> body) {
        return boundary("updatePull", ctx, "update_pull", String.valueOf(number),
                () -> super.updatePull(ctx, number, title, body));
    }

    @Override
    public void closePull(OpContext ctx, int number, String reason) {
        boundary("closePull", ctx, "close_pull", String.valueOf(number), () -> {
            super.closePull(ctx, number, reason);
            return null;
        });
    }

    @Override
    public void setPullLabels(OpContext ctx, int number, Set<String> labels) {
        boundary("setPullLabels", ctx, "set_pull_labels", String.valueOf(number), () -> {
            super.setPullLabels(ctx, number, labels);
            return null;
        });
    }

    @Override
    public Created<ReviewSnapshot> postReview(
            OpContext ctx, int prNumber, String headSha, ReviewEvent event, String body) {
        return boundary("postReview", ctx, "post_review", prNumber + ":" + headSha,
                () -> super.postReview(ctx, prNumber, headSha, event, body));
    }

    @Override
    public MergeResult mergePull(
            OpContext ctx, int number, String expectedHeadSha, String commitTitle, String commitMessage) {
        return boundary("mergePull", ctx, "merge_pull", number + ":" + expectedHeadSha, () -> {
            PullSnapshot current = pull(number).orElse(null);
            if (current == null) {
                return new MergeResult(MergeResult.Status.NOT_MERGEABLE, Optional.empty());
            }
            if (current.merged()) {
                return new MergeResult(MergeResult.Status.MERGED, current.mergeCommitSha());
            }
            if (!current.headSha().equals(expectedHeadSha)) {
                return new MergeResult(MergeResult.Status.HEAD_CHANGED, Optional.empty());
            }
            MergeResult result = super.mergePull(ctx, number, expectedHeadSha, commitTitle, commitMessage);
            seedPull(new PullSnapshot(
                    number, current.title(), current.body(), current.headRef(), current.headSha(), current.baseRef(),
                    false, true, result.mergeCommitSha(), current.labels(), current.updatedAt()));
            return result;
        });
    }

    @Override
    public UpdateBranchResult updateBranch(OpContext ctx, int number, String expectedHeadSha) {
        return boundary("updateBranch", ctx, "update_branch", number + ":" + expectedHeadSha,
                () -> super.updateBranch(ctx, number, expectedHeadSha));
    }
}
