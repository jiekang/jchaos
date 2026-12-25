package jchaos.stage;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import jchaos.fakes.GitFixture;
import jchaos.github.Labels;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import jchaos.publish.Templates;
import jchaos.store.Candidate;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.SyncKeys;

/**
 * The acceptance criteria of a stage day (the runbook's "Stage-mode acceptance" is the real-world version), as assertions on a {@link StageWorld} that has run
 * {@link StageWorld#runOneStageDay}. The in-process test and the end-to-end test call the same methods, so both prove
 * the same text:
 *
 * <blockquote>a scan over a fixture upstream creates one candidate per commit, every commit gets a {@code triage} job,
 * verdicts and {@code security} flags are published, no write other than ledger writes reaches the (WireMock) GitHub,
 * and {@code stage_blocked} is zero in a normal run.</blockquote>
 */
public final class StageAcceptance {

    /** The writes of the ledger (architecture 3.5.4): issues, comments, issue labels, repository labels. Nothing else. */
    private static final List<Pattern> LEDGER_WRITES = List.of(
            Pattern.compile("POST /repos/jiekang/jchaos/issues"),
            Pattern.compile("PATCH /repos/jiekang/jchaos/issues/[0-9]+"),
            Pattern.compile("PUT /repos/jiekang/jchaos/issues/[0-9]+/labels"),
            Pattern.compile("POST /repos/jiekang/jchaos/issues/[0-9]+/comments"),
            Pattern.compile("POST /repos/jiekang/jchaos/labels"));

    private StageAcceptance() {}

    /** All five criteria. */
    public static void verify(StageWorld world) {
        oneCandidatePerUpstreamCommit(world);
        everyCandidateHasOneTriageJobAndNothingElseRuns(world);
        verdictsAndSecurityFlagsAreRecorded(world);
        verdictsAndSecurityFlagsArePublished(world);
        dailySummaryIsPosted(world);
        publicationIsSettled(world);
        onlyLedgerWritesReachGitHub(world);
        stageBlockedIsZero(world);
    }

    /** Criterion 1: a scan over the fixture upstream creates one candidate per commit that has a bug id. */
    public static void oneCandidatePerUpstreamCommit(StageWorld world) {
        List<String> subjects = Arrays.asList(GitFixture.git(
                        world.upstream, "log", "--first-parent", "--since=2026-11-15", "--format=%s", "master")
                .strip()
                .split("\n"));
        List<String> expected = subjects.stream()
                .filter(s -> s.matches("^[0-9]{7}: .*"))
                .map(s -> "JDK-" + s.substring(0, 7))
                .toList();
        assertThat(expected).as("the fixture has commits with a bug id and one without").hasSize(StageWorld.BUGS.size());
        assertThat(subjects).hasSize(expected.size() + 1);

        assertThat(world.candidates()).extracting(Candidate::bugId).containsExactlyInAnyOrderElementsOf(expected);
        for (Candidate candidate : world.candidates()) {
            String commit = GitFixture.git(
                            world.upstream, "log", "--first-parent", "--format=%H", "--grep=^" + candidate.bugId().substring(4) + ": ", "master")
                    .strip();
            assertThat(candidate.upstreamCommit()).as(candidate.bugId()).isEqualTo(commit);
        }
        assertThat(world.events(EventTypes.CANDIDATE_CREATED)).hasSize(expected.size());
    }

    /** Criterion 2 and 3: every new commit gets a triage job (T1), and only triage jobs ran, to the end. */
    public static void everyCandidateHasOneTriageJobAndNothingElseRuns(StageWorld world) {
        for (Candidate candidate : world.candidates()) {
            List<Job> jobs = world.jobsOf(candidate.bugId());
            assertThat(jobs).as(candidate.bugId()).hasSize(1);
            assertThat(jobs.getFirst().kind()).isEqualTo(JobKind.TRIAGE);
            assertThat(jobs.getFirst().state()).as(candidate.bugId()).isEqualTo(JobState.SUCCEEDED);
            assertThat(jobs.getFirst().attempt()).isEqualTo(1);
        }
        assertThat(world.allJobs()).hasSameSizeAs(world.candidates()).allMatch(j -> j.kind() == JobKind.TRIAGE);
    }

    /** Criterion 4, the database half: the verdicts, the security flags and the rationale. */
    public static void verdictsAndSecurityFlagsAreRecorded(StageWorld world) {
        Candidate accepted = world.candidate(StageWorld.ACCEPTED_BUG);
        assertThat(accepted.status()).isEqualTo(CandidateStatus.STAGED);
        assertThat(accepted.triageVerdict()).contains(TriageVerdict.ACCEPT);
        assertThat(accepted.security()).isFalse();
        assertThat(accepted.triageReason()).contains("Stub triage: accepted.");

        Candidate excluded = world.candidate(StageWorld.EXCLUDED_BUG);
        assertThat(excluded.status()).isEqualTo(CandidateStatus.EXCLUDED);
        assertThat(excluded.triageVerdict()).contains(TriageVerdict.EXCLUDE);
        assertThat(excluded.security()).isFalse();
        assertThat(excluded.triageReason()).contains("Stub triage: excluded.");

        Candidate security = world.candidate(StageWorld.SECURITY_BUG);
        assertThat(security.status()).isEqualTo(CandidateStatus.STAGED);
        assertThat(security.triageVerdict()).contains(TriageVerdict.ACCEPT);
        assertThat(security.security()).isTrue();

        assertThat(world.events(EventTypes.TRIAGE_VERDICT)).hasSize(3);
        assertThat(world.events(EventTypes.LABEL_REVERTED))
                .as("the labels the daemon wrote were never fought over with the watcher")
                .isEmpty();
    }

    /** Criterion 4, the GitHub half: one issue per candidate, with verdict, rationale and synchronized labels. */
    public static void verdictsAndSecurityFlagsArePublished(StageWorld world) {
        for (Candidate candidate : world.candidates()) {
            long issues = world.github.issues().stream()
                    .filter(i -> i.path("title").asText().startsWith("[backport] " + candidate.bugId() + ":"))
                    .count();
            assertThat(issues).as("issues of " + candidate.bugId()).isEqualTo(1);
            JsonNode issue = world.github.candidateIssue(candidate.bugId()).orElseThrow();
            assertThat(candidate.issueNumber()).as(candidate.bugId()).hasValue(issue.path("number").asInt());
            assertThat(issue.path("body").asText())
                    .contains("**Verdict:** " + candidate.triageVerdict().orElseThrow().name())
                    .contains(candidate.triageReason().orElseThrow())
                    .contains("jchaos:v1");
        }

        JsonNode accepted = world.github.candidateIssue(StageWorld.ACCEPTED_BUG).orElseThrow();
        assertThat(FakeGitHub.labelsOf(accepted)).isEqualTo(Set.of(Labels.BACKPORT, "status:staged"));
        assertThat(accepted.path("state").asText()).isEqualTo("open");
        assertThat(accepted.path("body").asText()).contains("**Security:** No");

        JsonNode excluded = world.github.candidateIssue(StageWorld.EXCLUDED_BUG).orElseThrow();
        assertThat(FakeGitHub.labelsOf(excluded)).isEqualTo(Set.of(Labels.BACKPORT, "status:excluded"));
        assertThat(excluded.path("state").asText()).as("a terminal candidate closes its issue").isEqualTo("closed");
        assertThat(excluded.path("state_reason").asText()).isEqualTo("not_planned");

        JsonNode security = world.github.candidateIssue(StageWorld.SECURITY_BUG).orElseThrow();
        assertThat(FakeGitHub.labelsOf(security)).isEqualTo(Set.of(Labels.BACKPORT, "status:staged", Labels.CPU_SECURITY));
        assertThat(security.path("body").asText()).contains("**Security:** Yes (cpu-security)");
    }

    /**
     * Criterion 4, the summary: the control issue, the daily scan issue as it was posted right after the scan (so every
     * commit is still "triage pending"), and the daily report of that UTC day as a comment on it, posted by the first
     * pass after midnight.
     */
    public static void dailySummaryIsPosted(StageWorld world) {
        assertThat(world.github.issueTitled(Templates.controlIssueTitle())).isPresent();

        LocalDate today = LocalDate.now(world.clock);
        String title = Templates.dailyScanTitle(today, true);
        assertThat(title).isEqualTo("[stage] [jchaos] Daily scan " + today);
        JsonNode daily = world.github.issueTitled(title).orElseThrow();
        assertThat(daily.path("body").asText())
                .contains(StageWorld.ACCEPTED_BUG, StageWorld.EXCLUDED_BUG, StageWorld.SECURITY_BUG)
                .contains("**Commits scanned:** 4")
                .contains("**Accepted:** 0")
                .contains("**Excluded:** 0")
                .contains("**Triage pending:** 3")
                .contains("**Skipped (no JBS ID):** 1")
                .contains("**Security items:** 0")
                .contains("**Staged candidates:** 0")
                .contains("**Stage blocked operations:** 0");

        List<String> comments = world.github.commentBodies(daily.path("number").asInt());
        assertThat(comments).hasSize(1);
        assertThat(comments.getFirst())
                .contains("**Commits triaged:** 3")
                .contains("**Accepted:** 2 (1 security)")
                .contains("**Excluded:** 1")
                .contains("**Jobs succeeded:** 3")
                .contains("**Staged candidates:** 2")
                .contains("**Stage blocked operations:** 0")
                .contains("<!-- jchaos:comment daily_report:" + today + " -->");
    }

    /**
     * Criterion 4, the loop: everything is published, so another pass has nothing left to do and sends GitHub nothing,
     * and every candidate has its published signature.
     */
    public static void publicationIsSettled(StageWorld world) {
        for (Candidate candidate : world.candidates()) {
            assertThat(world.store.syncState(SyncKeys.published(candidate.bugId()))).as(candidate.bugId()).isPresent();
        }
        assertThat(world.store.syncState(SyncKeys.GITHUB_UNREACHABLE_SINCE)).isEmpty();
        int writes = world.github.writes().size();

        world.publish();

        assertThat(world.github.writes()).as("a settled publication loop writes nothing").hasSize(writes);
    }

    /** Criterion 5, first half: nothing but ledger writes reached GitHub. */
    public static void onlyLedgerWritesReachGitHub(StageWorld world) {
        List<String> writes = world.github.writes();
        assertThat(writes).isNotEmpty();
        assertThat(writes).allSatisfy(write -> assertThat(LEDGER_WRITES).anyMatch(p -> p.matcher(write).matches()));
        // The run did use every kind of ledger write, so the list above is not trivially satisfied.
        assertThat(writes).anyMatch(w -> w.equals("POST /repos/jiekang/jchaos/issues"));
        assertThat(writes).anyMatch(w -> w.matches("PATCH /repos/jiekang/jchaos/issues/[0-9]+"));
        assertThat(writes).anyMatch(w -> w.matches("PUT /repos/jiekang/jchaos/issues/[0-9]+/labels"));
        assertThat(writes).anyMatch(w -> w.matches("POST /repos/jiekang/jchaos/issues/[0-9]+/comments"));
        assertThat(world.github.requests())
                .as("no git, ref, PR, review, merge or tag endpoint was touched, not even to read")
                .noneMatch(r -> r.contains("/git/") || r.contains("/merges") || r.contains("/reviews") || r.contains("/tags"));
        assertThat(world.github.unrouted()).as("requests the ledger model has no route for").isEmpty();
    }

    /** Criterion 5, second half: the gateway refused nothing, because nothing asked for a code write. */
    public static void stageBlockedIsZero(StageWorld world) {
        assertThat(world.stageBlocked()).isEmpty();
    }
}
