package jchaos.publish;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.LinkedHashSet;
import java.util.Objects;
import java.util.Set;
import jchaos.github.GatewayOperation;
import jchaos.github.GitHubGateway;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;

/**
 * Synchronizes candidate status from SQLite to GitHub issue labels and state (architecture 4.2.1, 4.3, 8.4).
 *
 * <p>Rule: the SQLite row is updated FIRST, then GitHub issue labels ({@code status:<status>}, {@code cpu-security}).
 * When a candidate reaches a terminal state ({@code merged}, {@code excluded}, {@code closed}, {@code failed}), the
 * issue is closed (as {@code completed} for {@code merged}, as {@code not_planned} for others).
 */
@ApplicationScoped
public class LabelMirror {

    private final GitHubGateway gateway;

    @Inject
    public LabelMirror(GitHubGateway gateway) {
        this.gateway = Objects.requireNonNull(gateway, "gateway");
    }

    /**
     * Computes the system-owned labels for a candidate.
     */
    public Set<String> computeLabels(Candidate candidate) {
        return labelsFor(candidate);
    }

    /** The system-owned labels of a candidate: {@code backport}, its {@code status:*} label, and {@code cpu-security}. */
    public static Set<String> labelsFor(Candidate candidate) {
        Set<String> labels = new LinkedHashSet<>();
        labels.add(Labels.BACKPORT);
        labels.add(candidate.status().label());
        if (candidate.security()) {
            labels.add(Labels.CPU_SECURITY);
        }
        return labels;
    }

    /** The system-owned labels of a PR: {@code review:approved}, {@code ci:safe-to-merge}, and {@code cpu-security}. */
    public static Set<String> pullLabelsFor(boolean approved, boolean waived, boolean security) {
        Set<String> labels = new LinkedHashSet<>();
        if (approved) {
            labels.add(Labels.REVIEW_APPROVED);
        }
        if (waived) {
            labels.add(Labels.CI_SAFE_TO_MERGE);
        }
        if (security) {
            labels.add(Labels.CPU_SECURITY);
        }
        return labels;
    }

    /**
     * Synchronizes system-owned labels for a pull request.
     */
    public void mirrorPull(OpContext ctx, int prNumber, Set<String> desiredLabels) {
        gateway.setPullLabels(ctx, prNumber, desiredLabels);
    }

    /**
     * Synchronizes labels, issue body, and open/closed state for a candidate with an existing issue number.
     */
    public void mirrorCandidate(OpContext ctx, Candidate candidate) {
        if (candidate.issueNumber().isEmpty()) {
            return;
        }
        int issueNumber = candidate.issueNumber().getAsInt();

        // 1. Synchronize system-owned labels
        Set<String> desiredLabels = computeLabels(candidate);
        gateway.setIssueLabels(ctx, issueNumber, desiredLabels);

        // 2. Synchronize issue body (triage verdict and rationale)
        String body = Templates.candidateIssueBody(candidate);
        gateway.updateIssue(ctx, issueNumber, IssueUpdate.body(body));

        // 3. Close issue if candidate is in a terminal state
        if (candidate.status().isTerminal()) {
            IssueUpdate.Reason reason = candidate.status() == CandidateStatus.MERGED
                    ? IssueUpdate.Reason.COMPLETED
                    : IssueUpdate.Reason.NOT_PLANNED;
            gateway.updateIssue(ctx, issueNumber, IssueUpdate.close(reason));
        }
    }
}
