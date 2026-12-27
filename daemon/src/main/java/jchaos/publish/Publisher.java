package jchaos.publish;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import jchaos.github.Created;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.Markers;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;

/**
 * Publishes candidate issues, daily summaries, and control issues to GitHub (architecture 4.2, 4.3, 6).
 */
@ApplicationScoped
public class Publisher {

    private final GitHubGateway gateway;
    private final StateStore store;
    private final LabelMirror labelMirror;

    @Inject
    public Publisher(GitHubGateway gateway, StateStore store, LabelMirror labelMirror) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
        this.store = Objects.requireNonNull(store, "store");
        this.labelMirror = Objects.requireNonNull(labelMirror, "labelMirror");
    }

    /**
     * Ensures an issue exists on GitHub for the candidate and records {@code issue_number} in SQLite.
     *
     * @return the GitHub issue number
     */
    public int ensureCandidateIssue(OpContext ctx, Candidate candidate) {
        if (candidate.issueNumber().isPresent()) {
            return candidate.issueNumber().getAsInt();
        }

        Markers.BackportMarker marker = new Markers.BackportMarker(candidate.bugId(), candidate.upstreamCommit());
        String title = Templates.candidateIssueTitle(candidate.bugId(), candidate.title());
        String body = Templates.candidateIssueBody(candidate);
        Set<String> labels = labelMirror.computeLabels(candidate);

        Created<IssueSnapshot> created = gateway.ensureIssue(ctx, marker, title, body, labels);
        int issueNumber = created.value().number();

        // Update candidate in SQLite if issueNumber was not present
        store.run(Durability.NORMAL, writer -> {
            writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.create().setIssueNumber(issueNumber));
        });

        return issueNumber;
    }

    /**
     * Publishes or updates candidate issue and synchronizes its labels and lifecycle status.
     */
    public void syncCandidate(OpContext ctx, Candidate candidate) {
        int issueNumber = ensureCandidateIssue(ctx, candidate);
        Candidate current = candidate.issueNumber().isPresent()
                ? candidate
                : store.candidate(candidate.bugId()).orElse(candidate);
        labelMirror.mirrorCandidate(ctx, current);
    }

    /**
     * Synchronizes all existing candidates with recorded issue numbers.
     */
    public void syncAllCandidates(OpContext ctx) {
        List<Candidate> all = store.candidatesByStatus(EnumSet.allOf(CandidateStatus.class));
        for (Candidate candidate : all) {
            if (candidate.issueNumber().isPresent()) {
                labelMirror.mirrorCandidate(ctx, candidate);
            }
        }
    }

    /**
     * Ensures the {@code [jchaos] Control} issue exists and records its issue number in {@code sync_state}.
     */
    public IssueSnapshot ensureControlIssue(OpContext ctx) {
        String title = Templates.controlIssueTitle();
        String body = Templates.controlIssueBody();
        Created<IssueSnapshot> created = gateway.ensureIssueByTitle(ctx, title, body, Set.of());
        int number = created.value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState(SyncKeys.CONTROL_ISSUE, String.valueOf(number));
        });

        return created.value();
    }

    /**
     * Publishes the daily scan summary issue and records its issue number in {@code sync_state}.
     */
    public IssueSnapshot publishDailyScanSummary(OpContext ctx, Templates.DailyScanData data) {
        String title = Templates.dailyScanTitle(data.date(), data.stageMode());
        String body = Templates.dailyScanSummary(data);
        Created<IssueSnapshot> created = gateway.ensureIssueByTitle(ctx, title, body, Set.of());
        int number = created.value().number();

        store.run(Durability.NORMAL, writer -> {
            writer.putSyncState(SyncKeys.DAILY_ISSUE, String.valueOf(number));
        });

        return created.value();
    }
}
