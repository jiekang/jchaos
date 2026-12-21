package jchaos.publish;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import jchaos.fakes.RecordingGitHubGateway;
import jchaos.github.IssueSnapshot;
import jchaos.github.IssueUpdate;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.model.CandidateStatus;
import jchaos.model.TriageVerdict;
import jchaos.store.Candidate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LabelMirrorTest {

    private RecordingGitHubGateway gateway;
    private LabelMirror labelMirror;
    private OpContext ctx;

    @BeforeEach
    void setUp() {
        gateway = new RecordingGitHubGateway();
        labelMirror = new LabelMirror(gateway);
        ctx = OpContext.none();
    }

    @Test
    void computeLabelsIncludesBackportStatusAndSecurity() {
        Candidate candidate = new Candidate(
                "JDK-8212345",
                "Fix NPE",
                "0123456789abcdef0123456789abcdef01234567",
                true,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("ok"),
                CandidateStatus.PR_OPEN,
                OptionalInt.of(42),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                Instant.now(),
                Instant.now());

        Set<String> labels = labelMirror.computeLabels(candidate);
        assertThat(labels).containsExactly(Labels.BACKPORT, "status:pr-open", Labels.CPU_SECURITY);
    }

    @Test
    void computeLabelsExcludesSecurityWhenFalse() {
        Candidate candidate = new Candidate(
                "JDK-8212345",
                "Fix NPE",
                "0123456789abcdef0123456789abcdef01234567",
                false,
                Optional.empty(),
                Optional.empty(),
                CandidateStatus.DISCOVERED,
                OptionalInt.of(42),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                Instant.now(),
                Instant.now());

        Set<String> labels = labelMirror.computeLabels(candidate);
        assertThat(labels).containsExactly(Labels.BACKPORT, "status:discovered");
    }

    @Test
    void mirrorCandidateSkipsCandidateWithoutIssueNumber() {
        Candidate candidate = new Candidate(
                "JDK-8212345",
                "Fix NPE",
                "0123456789abcdef0123456789abcdef01234567",
                false,
                Optional.empty(),
                Optional.empty(),
                CandidateStatus.DISCOVERED,
                OptionalInt.empty(),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                Instant.now(),
                Instant.now());

        labelMirror.mirrorCandidate(ctx, candidate);
        assertThat(gateway.labelUpdates()).isEmpty();
        assertThat(gateway.issueUpdates()).isEmpty();
    }

    @Test
    void mirrorCandidateUpdatesLabelsBodyAndClosesOnMerged() {
        Candidate candidate = new Candidate(
                "JDK-8212345",
                "Fix NPE",
                "0123456789abcdef0123456789abcdef01234567",
                false,
                Optional.of(TriageVerdict.ACCEPT),
                Optional.of("accepted"),
                CandidateStatus.MERGED,
                OptionalInt.of(42),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                Instant.now(),
                Instant.now());

        labelMirror.mirrorCandidate(ctx, candidate);

        assertThat(gateway.labelUpdates()).hasSize(1);
        RecordingGitHubGateway.SetIssueLabelsCall labelCall = gateway.labelUpdates().get(0);
        assertThat(labelCall.number()).isEqualTo(42);
        assertThat(labelCall.labels()).containsExactly(Labels.BACKPORT, "status:merged");

        assertThat(gateway.issueUpdates()).hasSize(2);

        IssueUpdate bodyUpdate = gateway.issueUpdates().get(0).update();
        assertThat(bodyUpdate.body()).isPresent();
        assertThat(bodyUpdate.body().get()).contains("**Verdict:** ACCEPT");

        IssueUpdate closeUpdate = gateway.issueUpdates().get(1).update();
        assertThat(closeUpdate.state()).contains(IssueUpdate.State.CLOSED);
        assertThat(closeUpdate.reason()).contains(IssueUpdate.Reason.COMPLETED);
    }

    @Test
    void mirrorCandidateClosesAsNotPlannedOnExcludedOrFailed() {
        Candidate candidate = new Candidate(
                "JDK-8212346",
                "Feature not in 11",
                "1234567890abcdef1234567890abcdef12345678",
                false,
                Optional.of(TriageVerdict.EXCLUDE),
                Optional.of("not applicable"),
                CandidateStatus.EXCLUDED,
                OptionalInt.of(99),
                Optional.empty(),
                OptionalInt.empty(),
                0,
                0,
                Optional.empty(),
                Optional.empty(),
                Instant.now(),
                Instant.now());

        labelMirror.mirrorCandidate(ctx, candidate);

        assertThat(gateway.issueUpdates()).hasSize(2);
        IssueUpdate closeUpdate = gateway.issueUpdates().get(1).update();
        assertThat(closeUpdate.state()).contains(IssueUpdate.State.CLOSED);
        assertThat(closeUpdate.reason()).contains(IssueUpdate.Reason.NOT_PLANNED);
    }

    @Test
    void pullLabelsForCombinesApprovedWaivedAndSecurity() {
        Set<String> all = LabelMirror.pullLabelsFor(true, true, true);
        assertThat(all).containsExactly(Labels.REVIEW_APPROVED, Labels.CI_SAFE_TO_MERGE, Labels.CPU_SECURITY);

        Set<String> waiverOnly = LabelMirror.pullLabelsFor(false, true, false);
        assertThat(waiverOnly).containsExactly(Labels.CI_SAFE_TO_MERGE);

        Set<String> approvedOnly = LabelMirror.pullLabelsFor(true, false, false);
        assertThat(approvedOnly).containsExactly(Labels.REVIEW_APPROVED);

        Set<String> none = LabelMirror.pullLabelsFor(false, false, false);
        assertThat(none).isEmpty();
    }

    @Test
    void mirrorPullUpdatesPullLabelsOnGateway() {
        labelMirror.mirrorPull(ctx, 42, Set.of(Labels.CI_SAFE_TO_MERGE));
        assertThat(gateway.pullLabelUpdates()).hasSize(1);
        assertThat(gateway.pullLabelUpdates().get(0).number()).isEqualTo(42);
        assertThat(gateway.pullLabelUpdates().get(0).labels()).containsExactly(Labels.CI_SAFE_TO_MERGE);
    }
}
