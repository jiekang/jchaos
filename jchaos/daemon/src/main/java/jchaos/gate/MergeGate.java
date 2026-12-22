package jchaos.gate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jchaos.config.Confidence;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.git.MirrorManager;
import jchaos.github.CiJobNames;
import jchaos.github.GitHubGateway;
import jchaos.github.Labels;
import jchaos.github.OpContext;
import jchaos.github.PullSnapshot;
import jchaos.model.JobKind;
import jchaos.publish.LabelMirror;
import jchaos.model.JobState;
import jchaos.publish.Templates;
import jchaos.result.JobContract;
import jchaos.result.JobResult;
import jchaos.result.Outcome;
import jchaos.result.Verdict;
import jchaos.store.Candidate;
import jchaos.store.CiAssessJob;
import jchaos.store.CiRun;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.watch.CiEvidenceCollector;
import jchaos.watch.CiEvidenceStore;
import jchaos.watch.CiFailureLog;
import jchaos.watch.triggers.T12MergeTrigger;

/**
 * Deterministic daemon Merge Gate evaluating G1 to G5 conditions for a PR head SHA (architecture 8.3, WP4.4),
 * and evaluating CI assessment results against waiver conditions W1 to W6 (architecture 8.3.1, WP CA.5).
 */
@ApplicationScoped
public class MergeGate {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern HEAD_PATTERN = Pattern.compile("[0-9a-f]{40}");
    private static final int EVENT_SCAN = 500;

    private final StateStore store;
    private final MirrorManager mirror;
    private final JchaosConfig config;
    private final CiEvidenceStore ciEvidenceStore;
    private final GitHubGateway gateway;

    @Inject
    public MergeGate(
            StateStore store,
            MirrorManager mirror,
            JchaosConfig config,
            CiEvidenceStore ciEvidenceStore,
            GitHubGateway gateway) {
        this.store = store;
        this.mirror = mirror;
        this.config = config;
        this.ciEvidenceStore = ciEvidenceStore;
        this.gateway = gateway;
    }

    public MergeGate(StateStore store, MirrorManager mirror) {
        this(store, mirror, null, null, null);
    }

    /**
     * Records the result of an evaluation as {@code gate_evaluated}, unless the newest {@code gate_evaluated} event of
     * {@code bugId} (a candidate, or the release tag of a version-bump PR) already says the same for the same head. The
     * train evaluates on every cycle, so only a change is an event.
     */
    public void recordEvaluation(String bugId, String headSha, Evaluation eval) {
        NewEvent event = NewEvent.of(EventTypes.GATE_EVALUATED)
                .bug(bugId)
                .with("head_sha", headSha)
                .with("G1", eval.g1() ? "pass" : "fail")
                .with("G2", eval.g2() ? "pass" : "fail")
                .with("G3", eval.g3() ? "pass" : "fail")
                .with("G4", eval.g4() ? "pass" : "fail")
                .with("G5", eval.g5() ? "pass" : "fail");
        store.run(Durability.NORMAL, writer -> {
            boolean unchanged = writer.eventsOf(bugId, EVENT_SCAN).stream()
                    .filter(e -> EventTypes.GATE_EVALUATED.equals(e.type()))
                    .findFirst()
                    .flatMap(Event::detailJson)
                    .map(detail -> sameDetail(detail, event.detail()))
                    .orElse(false);
            if (!unchanged) {
                writer.appendEvent(event);
            }
        });
    }

    private static boolean sameDetail(String json, java.util.Map<String, Object> expected) {
        try {
            JsonNode node = JSON.readTree(json);
            return expected.entrySet().stream()
                    .allMatch(e -> node.hasNonNull(e.getKey()) && node.get(e.getKey()).asText().equals(e.getValue().toString()));
        } catch (IOException e) {
            return false;
        }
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

        // A master sync merge: first parent is the reviewed head, second parent is already on master
        // (an ancestor of, or equal to, the current master tip). A second parent that descends from master,
        // or any other commit, would bring unreviewed code in, so it never inherits the approval.
        if (parents.size() == 2 && parents.get(0).equals(reviewedSha)) {
            String otherParent = parents.get(1);
            String originBaseSha = mirror.resolve(mirror.originBase()).orElse("");
            return !originBaseSha.isBlank() && mirror.isAncestor(otherParent, originBaseSha);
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
        return CiEvidenceCollector.failedJobs(run).stream().noneMatch(CiJobNames::isBuild);
    }

    /**
     * G4: Tier1 tests green on CI run for currentHeadSha (all test jobs succeeded, or every failed
     * test job is covered by a CI waiver recorded in SQLite).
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
        List<String> failed = CiEvidenceCollector.failedJobs(run);
        List<String> failedTests = failed.stream().filter(CiJobNames::isTest).toList();
        if (failedTests.isEmpty()) {
            return true;
        }
        if (run.waiverJobId().isEmpty()) {
            return false;
        }
        Set<String> waived = new HashSet<>(waivedJobs(run));
        return waived.containsAll(failedTests);
    }

    public static List<String> waivedJobs(CiRun run) {
        if (run.waivedJobsJson().isEmpty()) {
            return List.of();
        }
        try {
            return List.of(JSON.readValue(run.waivedJobsJson().get(), String[].class));
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    // ---- CI Assessment and Waiver Evaluation (W1 to W6, architecture 8.3.1)

    public enum WaiverDecision {
        GRANTED,
        REFUSED
    }

    public record WaiverCheck(
            boolean granted,
            Optional<String> failingCondition,
            Optional<CiAssessJob.Target> target,
            Optional<JobResult> result) {

        public static WaiverCheck grant(CiAssessJob.Target target, JobResult result) {
            return new WaiverCheck(true, Optional.empty(), Optional.of(target), Optional.of(result));
        }

        public static WaiverCheck refuse(String condition, Optional<CiAssessJob.Target> target, Optional<JobResult> result) {
            return new WaiverCheck(false, Optional.of(condition), target, result);
        }
    }

    /**
     * Evaluates conditions W1 through W6 for a ci-assess job result.
     *
     * @param job the ci-assess job
     * @return the waiver check result
     */
    public WaiverCheck evaluateWaiver(Job job) {
        if (job == null || job.kind() != JobKind.CI_ASSESS || job.state() != JobState.SUCCEEDED) {
            return WaiverCheck.refuse("W1", Optional.empty(), Optional.empty());
        }

        Optional<CiAssessJob.Target> targetOpt = targetFromJobStarted(job);
        if (targetOpt.isEmpty() || job.resultJson().isEmpty()) {
            return WaiverCheck.refuse("W1", Optional.empty(), Optional.empty());
        }

        CiAssessJob.Target target = targetOpt.get();
        JobResult result;
        try {
            result = JobContract.parseResult(job.resultJson().get());
        } catch (Exception e) {
            return WaiverCheck.refuse("W1", Optional.of(target), Optional.empty());
        }

        // W2: outcome UNRELATED and confidence at least ci.waiver.min-confidence
        if (result.outcome() != Outcome.UNRELATED || result.confidence().isEmpty()) {
            return WaiverCheck.refuse("W2", Optional.of(target), Optional.of(result));
        }
        Confidence minConf = (config != null && config.ci() != null && config.ci().waiver() != null)
                ? config.ci().waiver().minConfidence()
                : Confidence.HIGH;
        if (!result.confidence().get().atLeast(minConf)) {
            return WaiverCheck.refuse("W2", Optional.of(target), Optional.of(result));
        }

        // W3: set equality with ci_runs.failed_jobs_json, every verdict unrelated,
        // whitespace-normalised verbatim evidence match against daemon-private ci-evidence/ copy of ci-failure.log
        Optional<CiRun> ciRunOpt = store.ciRun(target.prNumber(), target.headSha());
        if (ciRunOpt.isEmpty()) {
            return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
        }
        CiRun ciRun = ciRunOpt.get();
        if (ciRun.runId().isEmpty() || ciRun.runId().getAsLong() != target.runId()) {
            return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
        }
        List<String> failedJobs = CiEvidenceCollector.failedJobs(ciRun);
        if (failedJobs.isEmpty() || result.failures().isEmpty()) {
            return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
        }
        Set<String> failedSet = new HashSet<>(failedJobs);
        Set<String> resultSet = result.failures().stream().map(JobResult.Failure::job).collect(Collectors.toSet());
        if (!failedSet.equals(resultSet) || result.failures().size() != failedJobs.size()) {
            return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
        }
        for (JobResult.Failure failure : result.failures()) {
            if (failure.verdict() != Verdict.UNRELATED) {
                return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
            }
        }
        Optional<String> privateLogOpt = ciEvidenceStore != null
                ? ciEvidenceStore.privateFailureLog(target.prNumber(), target.headSha(), target.runId())
                : Optional.empty();
        if (privateLogOpt.isEmpty()) {
            return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
        }
        String privateLog = privateLogOpt.get();
        for (JobResult.Failure failure : result.failures()) {
            Optional<String> sectionText = CiFailureLog.section(privateLog, failure.job());
            if (sectionText.isEmpty()) {
                return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
            }
            String normSection = normalizeWhitespace(sectionText.get());
            String normEvidence = normalizeWhitespace(failure.evidence());
            if (normEvidence.isEmpty() || !normSection.contains(normEvidence)) {
                return WaiverCheck.refuse("W3", Optional.of(target), Optional.of(result));
            }
        }

        // W4: at most ci.waiver.max-failed-jobs and none a build job
        int maxFailed = (config != null && config.ci() != null && config.ci().waiver() != null)
                ? config.ci().waiver().maxFailedJobs()
                : 3;
        if (failedJobs.size() > maxFailed) {
            return WaiverCheck.refuse("W4", Optional.of(target), Optional.of(result));
        }
        for (String jobName : failedJobs) {
            if (CiJobNames.isBuild(jobName)) {
                return WaiverCheck.refuse("W4", Optional.of(target), Optional.of(result));
            }
        }

        // W5: head and G1 recheck
        Optional<Candidate> candOpt = store.candidate(job.bugId());
        if (candOpt.isEmpty()) {
            return WaiverCheck.refuse("W5", Optional.of(target), Optional.of(result));
        }
        Candidate candidate = candOpt.get();
        if (candidate.prNumber().isEmpty() || candidate.prNumber().getAsInt() != target.prNumber()) {
            return WaiverCheck.refuse("W5", Optional.of(target), Optional.of(result));
        }
        if (candidate.branch().isPresent() && gateway != null) {
            Optional<String> remoteHead = gateway.remoteBranch(candidate.branch().get());
            if (remoteHead.isPresent() && !remoteHead.get().equals(target.headSha())) {
                return WaiverCheck.refuse("W5", Optional.of(target), Optional.of(result));
            }
        }
        if (!evaluateG1(candidate, target.headSha())) {
            return WaiverCheck.refuse("W5", Optional.of(target), Optional.of(result));
        }

        // W6: production mode and ci.waiver.enabled
        boolean isProd = config != null && config.mode() == Mode.PRODUCTION;
        boolean waiverEnabled = config != null && config.ci() != null && config.ci().waiver() != null && config.ci().waiver().enabled();
        if (!isProd || !waiverEnabled) {
            return WaiverCheck.refuse("W6", Optional.of(target), Optional.of(result));
        }

        return WaiverCheck.grant(target, result);
    }

    /**
     * Applies the waiver check result: on grant, records in SQLite (FULL durability), writes ci_waiver_granted,
     * posts the PR comment and invokes the label hook; on refusal, writes ci_waiver_refused.
     *
     * @param job the ci-assess job
     * @param check the evaluated waiver check
     * @return the decision taken
     */
    public WaiverDecision applyWaiverDecision(Job job, WaiverCheck check) {
        if (check.granted()) {
            CiAssessJob.Target target = check.target().orElseThrow();
            JobResult result = check.result().orElseThrow();
            List<String> waivedJobsList = result.failures().stream().map(JobResult.Failure::job).toList();
            String waivedJobsJson;
            try {
                waivedJobsJson = JSON.writeValueAsString(waivedJobsList);
            } catch (JsonProcessingException e) {
                throw new RuntimeException(e);
            }

            Optional<CiRun> runOpt = store.ciRun(target.prNumber(), target.headSha());
            boolean alreadyRecorded = runOpt.isPresent()
                    && runOpt.get().waiverJobId().isPresent()
                    && runOpt.get().waiverJobId().get().equals(job.jobId());

            if (!alreadyRecorded) {
                store.run(Durability.FULL, writer -> {
                    writer.recordCiWaiver(target.prNumber(), target.headSha(), target.runId(), job.jobId(), waivedJobsJson);
                    writer.appendEvent(NewEvent.of(EventTypes.CI_WAIVER_GRANTED)
                            .bug(job.bugId())
                            .job(job.jobId())
                            .with("head_sha", target.headSha())
                            .with("run_id", target.runId())
                            .with("pr_number", target.prNumber())
                            .with("jobs", waivedJobsList));
                });
            }

            if (gateway != null) {
                OpContext ctx = OpContext.job(job.bugId(), job.jobId());
                String commentKey = "ci-waiver:" + target.headSha();
                String commentBody = Templates.ciWaiverBody(result);
                gateway.ensureComment(ctx, target.prNumber(), commentKey, commentBody);
                applyWaiverLabel(ctx, target.prNumber(), target.headSha());
            }

            return WaiverDecision.GRANTED;
        } else {
            // A job that was granted, or refused, has its decision. The later checks of the same job (every cycle,
            // and after the head moved) must not turn a grant into a refusal in the record.
            boolean alreadyRefused = store.eventsOf(job.bugId(), EVENT_SCAN).stream()
                    .anyMatch(e -> (EventTypes.CI_WAIVER_REFUSED.equals(e.type()) || EventTypes.CI_WAIVER_GRANTED.equals(e.type()))
                            && e.jobId().filter(job.jobId()::equals).isPresent());

            if (!alreadyRefused) {
                String condition = check.failingCondition().orElse("W1");
                String headSha = check.target().map(CiAssessJob.Target::headSha).orElse("");
                long runId = check.target().map(CiAssessJob.Target::runId).orElse(0L);
                int prNumber = check.target().map(CiAssessJob.Target::prNumber).orElse(0);

                store.run(Durability.NORMAL, writer -> {
                    writer.appendEvent(NewEvent.of(EventTypes.CI_WAIVER_REFUSED)
                            .bug(job.bugId())
                            .job(job.jobId())
                            .with("head_sha", headSha)
                            .with("run_id", runId)
                            .with("pr_number", prNumber)
                            .with("condition", condition));
                });
            }

            return WaiverDecision.REFUSED;
        }
    }

    /**
     * Evaluates and applies the waiver decision for a completed ci-assess job.
     *
     * @param job the ci-assess job
     * @return the decision taken
     */
    public WaiverDecision processCiWaiver(Job job) {
        WaiverCheck check = evaluateWaiver(job);
        return applyWaiverDecision(job, check);
    }

    /**
     * Label hook for CA.5a: sets {@code ci:safe-to-merge} label on the PR, provided the remote head still equals {@code headSha}.
     */
    protected void applyWaiverLabel(OpContext ctx, int prNumber, String headSha) {
        if (gateway == null) {
            return;
        }
        Optional<PullSnapshot> pullOpt = gateway.pull(prNumber);
        if (pullOpt.isEmpty() || !pullOpt.get().headSha().equals(headSha)) {
            return;
        }
        Optional<Candidate> candOpt = store.candidateByPr(prNumber);
        boolean approved = candOpt.map(c -> evaluateG1(c, headSha)).orElse(true);
        boolean security = candOpt.map(Candidate::security).orElse(false);
        Set<String> labels = LabelMirror.pullLabelsFor(approved, true, security);
        gateway.setPullLabels(ctx, prNumber, labels);
    }

    public static String normalizeWhitespace(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("\\s+", " ").trim();
    }

    private Optional<CiAssessJob.Target> targetFromJobStarted(Job job) {
        for (Event event : store.eventsOf(job.bugId(), EVENT_SCAN)) {
            if (EventTypes.JOB_STARTED.equals(event.type())
                    && event.jobId().filter(job.jobId()::equals).isPresent()
                    && event.detailJson().isPresent()) {
                try {
                    JsonNode detail = JSON.readTree(event.detailJson().get());
                    if (!detail.hasNonNull("head_sha") || !detail.hasNonNull("pr_number")) {
                        continue;
                    }
                    String headSha = detail.get("head_sha").asText("");
                    int prNumber = detail.get("pr_number").asInt(0);
                    long runId = 0L;
                    if (detail.hasNonNull("ci_run_id")) {
                        runId = detail.get("ci_run_id").asLong(0L);
                    } else if (detail.hasNonNull("run_id")) {
                        runId = detail.get("run_id").asLong(0L);
                    }
                    if (prNumber > 0 && runId > 0 && HEAD_PATTERN.matcher(headSha).matches()) {
                        return Optional.of(new CiAssessJob.Target(prNumber, headSha, runId));
                    }
                } catch (IOException e) {
                    // ignore
                }
            }
        }
        return Optional.empty();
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
