package jchaos.gate;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Optional;
import jchaos.git.MirrorManager;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.store.Candidate;
import jchaos.store.CiRun;
import jchaos.store.Job;
import jchaos.store.StateStore;
import jchaos.watch.triggers.T12MergeTrigger;

/**
 * Deterministic daemon Merge Gate evaluating G1 to G5 conditions for a PR head SHA (architecture 8.3, WP4.4).
 */
@ApplicationScoped
public class MergeGate {

    private final StateStore store;
    private final MirrorManager mirror;

    @Inject
    public MergeGate(StateStore store, MirrorManager mirror) {
        this.store = store;
        this.mirror = mirror;
    }

    /**
     * Evaluates all merge gates G1 through G5 for the given candidate and current PR head SHA.
     *
     * @param candidate      the candidate row
     * @param prNumber       the PR number
     * @param currentHeadSha the current PR head SHA
     * @return the gate evaluation result
     */
    public Evaluation evaluate(Candidate candidate, int prNumber, String currentHeadSha) {
        String baseSha = mirror.resolve(mirror.originBase()).orElse("");

        boolean g1 = evaluateG1(candidate, currentHeadSha);
        boolean g2 = !baseSha.isBlank() && evaluateG2(baseSha, currentHeadSha);
        boolean g3 = evaluateG3(prNumber, currentHeadSha);
        boolean g4 = evaluateG4(prNumber, currentHeadSha);
        boolean g5 = !baseSha.isBlank() && evaluateG5(baseSha, currentHeadSha);

        return new Evaluation(g1, g2, g3, g4, g5);
    }

    /**
     * Evaluates merge gates G1 through G5 for a version-bump PR (architecture 5.4.2).
     * G1 is replaced by checking the exact diff of make/autoconf/version-numbers.
     */
    public Evaluation evaluateVersionBump(int prNumber, String baseSha, String headSha, String expectedUpdate, String expectedDate) {
        boolean g1 = evaluateVersionBumpG1(baseSha, headSha, expectedUpdate, expectedDate);
        boolean g2 = !baseSha.isBlank() && evaluateG2(baseSha, headSha);
        boolean g3 = evaluateG3(prNumber, headSha);
        boolean g4 = evaluateG4(prNumber, headSha);
        boolean g5 = !baseSha.isBlank() && evaluateG5(baseSha, headSha);

        return new Evaluation(g1, g2, g3, g4, g5);
    }

    /**
     * Checks the exact diff of a version-bump PR.
     */
    public boolean evaluateVersionBumpG1(String baseSha, String headSha, String expectedUpdate, String expectedDate) {
        if (!mirror.exists(baseSha) || !mirror.exists(headSha)) {
            return false;
        }
        List<String> changed = mirror.changedPaths(baseSha, headSha);
        if (changed.size() != 1 || !changed.contains(jchaos.release.bump.VersionNumbers.PATH)) {
            return false;
        }
        Optional<String> content = mirror.showFile(headSha, jchaos.release.bump.VersionNumbers.PATH);
        return content.isPresent() && jchaos.release.bump.VersionNumbers.matches(content.get(), expectedUpdate, expectedDate);
    }

    /**
     * G1: Reviewer verdict APPROVE with clean findings and passing/skipped tests.
     * Carries over to daemon sync commits (retrigger commits or clean branch updates).
     */
    public boolean evaluateG1(Candidate candidate, String currentHeadSha) {
        Optional<Job> latestReview = store.latestJob(candidate.bugId(), JobKind.REVIEW);
        if (latestReview.isEmpty() || latestReview.get().state() != JobState.SUCCEEDED) {
            return false;
        }

        Optional<String> resultJson = latestReview.get().resultJson();
        if (resultJson.isEmpty()) {
            return false;
        }

        JobResult result;
        try {
            result = JobContract.parseResult(resultJson.get());
        } catch (Exception e) {
            return false;
        }

        if (result.outcome() != Outcome.APPROVE) {
            return false;
        }

        // Findings check: no blocker or major findings
        for (JobResult.Finding finding : result.findings()) {
            String severity = finding.severity().toLowerCase();
            if ("blocker".equals(severity) || "major".equals(severity)) {
                return false;
            }
        }

        // Tests check: pass or skipped with summary, never fail
        if (result.tests().isPresent()) {
            JobResult.Tests tests = result.tests().get();
            if ("fail".equalsIgnoreCase(tests.status())) {
                return false;
            }
            if ("skipped".equalsIgnoreCase(tests.status()) && result.summary().isBlank()) {
                return false;
            }
        }

        // Check if review was directly for currentHeadSha
        String reviewedSha = result.headSha().orElse("");
        if (reviewedSha.equals(currentHeadSha)) {
            return true;
        }

        // Carry-over check for daemon sync commits (architecture 8.3):
        if (reviewedSha.isBlank() || !mirror.exists(reviewedSha) || !mirror.exists(currentHeadSha)) {
            return false;
        }

        List<String> parents = mirror.parents(currentHeadSha);
        if (parents.size() == 1 && parents.get(0).equals(reviewedSha) && mirror.isEmptyCommit(currentHeadSha)) {
            return true;
        }

        if (parents.size() == 2 && parents.contains(reviewedSha)) {
            String otherParent = parents.get(0).equals(reviewedSha) ? parents.get(1) : parents.get(0);

            String originBaseSha = mirror.resolve(mirror.originBase()).orElse("");
            return !originBaseSha.isBlank() && (mirror.isAncestor(otherParent, originBaseSha) || mirror.isAncestor(originBaseSha, otherParent));
        }

        return false;
    }

    /**
     * G2: Clean apply onto current master base SHA.
     */
    public boolean evaluateG2(String baseSha, String currentHeadSha) {
        if (!mirror.exists(baseSha) || !mirror.exists(currentHeadSha)) {
            return false;
        }
        if (mirror.isAncestor(baseSha, currentHeadSha)) {
            return true;
        }
        return mirror.checkCleanMerge(currentHeadSha, baseSha);
    }

    /**
     * G3: Clean build on CI run for currentHeadSha.
     */
    public boolean evaluateG3(int prNumber, String currentHeadSha) {
        Optional<CiRun> runOpt = store.ciRun(prNumber, currentHeadSha);
        if (runOpt.isEmpty()) {
            return false;
        }
        CiRun run = runOpt.get();
        if (!"completed".equalsIgnoreCase(run.status().orElse(""))) {
            return false;
        }
        if ("success".equalsIgnoreCase(run.conclusion().orElse(""))) {
            return true;
        }
        String failedJobs = run.failedJobsJson().orElse("[]");
        return !failedJobs.contains("build-");
    }

    /**
     * G4: Tier1 tests green on CI run for currentHeadSha.
     */
    public boolean evaluateG4(int prNumber, String currentHeadSha) {
        Optional<CiRun> runOpt = store.ciRun(prNumber, currentHeadSha);
        if (runOpt.isEmpty()) {
            return false;
        }
        CiRun run = runOpt.get();
        if (!"completed".equalsIgnoreCase(run.status().orElse(""))) {
            return false;
        }
        if ("success".equalsIgnoreCase(run.conclusion().orElse(""))) {
            return true;
        }
        String failedJobs = run.failedJobsJson().orElse("[]");
        return !failedJobs.contains("test-");
    }

    /**
     * G5: Freshness: currentHeadSha already contains current master base SHA.
     */
    public boolean evaluateG5(String baseSha, String currentHeadSha) {
        if (!mirror.exists(baseSha) || !mirror.exists(currentHeadSha)) {
            return false;
        }
        return mirror.isAncestor(baseSha, currentHeadSha);
    }

    /**
     * Result of G1 through G5 evaluation.
     */
    public record Evaluation(boolean g1, boolean g2, boolean g3, boolean g4, boolean g5) {

        public boolean allPassed() {
            return g1 && g2 && g3 && g4 && g5;
        }

        public T12MergeTrigger.GateEvaluation toTriggerEvaluation() {
            return new T12MergeTrigger.GateEvaluation(g1, g2, g3, g4, g5);
        }
    }
}
