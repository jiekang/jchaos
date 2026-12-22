package jchaos.gate.train;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.gate.MergeGate;
import jchaos.git.GitReader;
import jchaos.git.MirrorManager;
import jchaos.github.GitHubGateway;
import jchaos.github.MergeResult;
import jchaos.github.OpContext;
import jchaos.github.UpdateBranchResult;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.Ulid;
import jchaos.pr.ResultProcessor;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.StateWriter;
import jchaos.watch.prereq.PrerequisiteService;
import jchaos.watch.triggers.T7MergeDriftTrigger;
import org.jboss.logging.Logger;

/**
 * Merge train managing sequential PR branch synchronization and squash merging (architecture 8.3, WP4.6).
 */
@ApplicationScoped
public class MergeTrain {

    private static final Logger LOG = Logger.getLogger(MergeTrain.class);

    private final StateStore store;
    private final GitHubGateway gateway;
    private final MirrorManager mirror;
    private final MergeGate mergeGate;
    private final PrerequisiteService prereqService;
    private final ResultProcessor resultProcessor;
    private final JchaosConfig config;
    private final Clock clock;

    @Inject
    public MergeTrain(
            StateStore store,
            GitHubGateway gateway,
            MirrorManager mirror,
            MergeGate mergeGate,
            PrerequisiteService prereqService,
            ResultProcessor resultProcessor,
            JchaosConfig config,
            Clock clock) {
        this.store = store;
        this.gateway = gateway;
        this.mirror = mirror;
        this.mergeGate = mergeGate;
        this.prereqService = prereqService;
        this.resultProcessor = resultProcessor;
        this.config = config;
        this.clock = clock;
    }

    /**
     * Advances the merge train by one step for the highest-priority PR.
     * Version-bump PRs have top priority over backport candidate PRs.
     *
     * @return true if a PR was merged or updated
     */
    public boolean advanceTrain() {
        if (processVersionBumpTrain()) {
            return true;
        }

        List<Candidate> candidates = getOrderedTrainCandidates();
        if (candidates.isEmpty()) {
            return false;
        }

        Candidate nextCandidate = candidates.get(0);
        return processTrainCandidate(nextCandidate);
    }

    private boolean processVersionBumpTrain() {
        jchaos.release.Schedule schedule = jchaos.release.Schedule.of(
                config.release().schedule(),
                config.repo().tagPrefix().orElse(""),
                config.scan().since()
        );

        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();

        for (jchaos.release.ScheduledRelease rel : schedule.entries()) {
            Optional<String> bumpJsonOpt = store.syncState("release_bump:" + rel.tag());
            if (bumpJsonOpt.isPresent()) {
                try {
                    jchaos.release.ReleaseBumpRecord bump = mapper.readValue(bumpJsonOpt.get(), jchaos.release.ReleaseBumpRecord.class);
                    if (bump.state() == jchaos.release.BumpState.OPENED && bump.bumpPr() != null && bump.bumpBranch() != null) {
                        return processVersionBumpCandidate(rel, bump, mapper);
                    }
                } catch (Exception e) {
                    LOG.error("Failed to parse release_bump for " + rel.tag(), e);
                }
            }
        }
        return false;
    }

    private boolean processVersionBumpCandidate(
            jchaos.release.ScheduledRelease rel,
            jchaos.release.ReleaseBumpRecord bump,
            com.fasterxml.jackson.databind.ObjectMapper mapper) {
        int prNumber = bump.bumpPr();
        String branch = bump.bumpBranch();
        OpContext ctx = OpContext.bug(rel.tag());

        Optional<String> remoteHeadOpt = gateway.remoteBranch(branch);
        if (remoteHeadOpt.isEmpty()) {
            return false;
        }
        String headSha = remoteHeadOpt.get();
        String originBaseSha = mirror.resolve(mirror.originBase()).orElse("");

        boolean containsBase = !originBaseSha.isBlank() && mirror.exists(originBaseSha) && mirror.exists(headSha) && mirror.isAncestor(originBaseSha, headSha);

        if (!containsBase) {
            boolean cleanMerge = mirror.exists(originBaseSha) && mirror.exists(headSha) && mirror.checkCleanMerge(headSha, originBaseSha);
            if (cleanMerge) {
                UpdateBranchResult res = gateway.updateBranch(ctx, prNumber, headSha);
                if (res == UpdateBranchResult.ACCEPTED) {
                    LOG.info("Updated version-bump branch " + branch + " to sync with master tip");
                    return true;
                }
            } else {
                gateway.closePull(ctx, prNumber, "Version bump merge conflict");
                jchaos.release.ReleaseBumpRecord closed = new jchaos.release.ReleaseBumpRecord(
                        jchaos.release.BumpState.CLOSED, branch, prNumber, originBaseSha);
                try {
                    String json = mapper.writeValueAsString(closed);
                    store.run(Durability.NORMAL, writer -> writer.putSyncState("release_bump:" + rel.tag(), json));
                } catch (Exception e) {
                    LOG.error("Failed to update closed bump record for " + rel.tag(), e);
                }
                return true;
            }
            return false;
        }

        String targetUpdate = jchaos.release.bump.VersionNumbers.extractUpdate(rel.version());
        String targetDate = rel.date().toString();

        MergeGate.Evaluation eval = mergeGate.evaluateVersionBump(prNumber, originBaseSha, headSha, targetUpdate, targetDate);
        if (eval.allPassed()) {
            String commitTitle = "Release prep: " + rel.version();
            String commitMsg = "Release prep: " + rel.version() + "\n\nAssisted-by: IBM Bob";

            MergeResult res = gateway.mergePull(ctx, prNumber, headSha, commitTitle, commitMsg);
            if (res.status() == MergeResult.Status.MERGED) {
                LOG.info("Version-bump PR #" + prNumber + " merged cleanly into master");
                gateway.deleteBranch(ctx, branch);
                jchaos.release.ReleaseBumpRecord merged = new jchaos.release.ReleaseBumpRecord(
                        jchaos.release.BumpState.MERGED, branch, prNumber, originBaseSha);
                try {
                    String json = mapper.writeValueAsString(merged);
                    store.run(Durability.NORMAL, writer -> writer.putSyncState("release_bump:" + rel.tag(), json));
                } catch (Exception e) {
                    LOG.error("Failed to update merged bump record for " + rel.tag(), e);
                }
                return true;
            }
        }

        return false;
    }

    /**
     * Orders candidates ready for the merge train:
     * 1. Version-bump PRs (if tracked as candidates)
     * 2. cpu-security PRs
     * 3. Oldest created_at first
     */
    public List<Candidate> getOrderedTrainCandidates() {
        List<Candidate> reviewing = store.candidatesByStatus(Set.of(CandidateStatus.REVIEWING, CandidateStatus.PR_OPEN));
        List<Candidate> eligible = new ArrayList<>();

        for (Candidate c : reviewing) {
            if (c.prNumber().isPresent() && c.branch().isPresent()) {
                eligible.add(c);
            }
        }

        eligible.sort(Comparator
                .comparing(Candidate::security).reversed()
                .thenComparing(Candidate::createdAt));

        return eligible;
    }

    private boolean processTrainCandidate(Candidate candidate) {
        int prNumber = candidate.prNumber().orElseThrow();
        String branch = candidate.branch().orElseThrow();
        OpContext ctx = OpContext.bug(candidate.bugId());

        Optional<String> remoteHeadOpt = gateway.remoteBranch(branch);
        if (remoteHeadOpt.isEmpty()) {
            return false;
        }
        String headSha = remoteHeadOpt.get();
        String originBaseSha = mirror.resolve(mirror.originBase()).orElse("");

        boolean containsBase = !originBaseSha.isBlank() && mirror.exists(originBaseSha) && mirror.exists(headSha) && mirror.isAncestor(originBaseSha, headSha);

        if (!containsBase) {
            // T7: Merge drift - branch needs sync with master tip
            boolean cleanMerge = mirror.exists(originBaseSha) && mirror.exists(headSha) && mirror.checkCleanMerge(headSha, originBaseSha);
            int fixCount = store.countJobs(candidate.bugId(), JobKind.FIX);
            int maxFixAttempts = config.limits().maxFixAttempts();

            T7MergeDriftTrigger.Decision decision = T7MergeDriftTrigger.evaluate(
                    new Ulid(clock).next(),
                    candidate,
                    prNumber,
                    headSha,
                    containsBase,
                    cleanMerge,
                    fixCount,
                    maxFixAttempts);

            if (decision.action() == T7MergeDriftTrigger.Action.UPDATE_BRANCH) {
                UpdateBranchResult res = gateway.updateBranch(ctx, prNumber, headSha);
                if (res == UpdateBranchResult.ACCEPTED) {
                    gateway.setPullLabels(ctx, prNumber, jchaos.publish.LabelMirror.pullLabelsFor(mergeGate.evaluateG1(candidate, headSha), false, candidate.security()));
                    LOG.info("updated branch for PR #" + prNumber + " to sync with master tip");
                    return true;
                }
            } else if (decision.action() == T7MergeDriftTrigger.Action.QUEUE_FIX && decision.job().isPresent()) {
                store.run(Durability.NORMAL, writer -> {
                    writer.updateCandidate(candidate.bugId(), Optional.of(CandidateStatus.REVIEWING), CandidatePatch.status(CandidateStatus.FIXING));
                    writer.insertJob(decision.job().get());
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(candidate.bugId()),
                            Optional.empty(),
                            Map.of("from", CandidateStatus.REVIEWING.wire(), "to", CandidateStatus.FIXING.wire(), "reason", "merge_drift_conflict")
                    ));
                });
                return true;
            } else if (decision.action() == T7MergeDriftTrigger.Action.CLOSE_CEILING_REACHED) {
                gateway.closePull(ctx, prNumber, "Fix ceiling reached during merge drift conflict");
                store.run(Durability.NORMAL, writer -> {
                    writer.updateCandidate(candidate.bugId(), Optional.empty(), CandidatePatch.status(CandidateStatus.CLOSED).setFailureReason("fix_ceiling_drift"));
                    cancelActiveJobs(writer, candidate.bugId(), "fix_ceiling_drift");
                });
                resultProcessor.closeCandidateIssue(candidate.bugId(), CandidateStatus.CLOSED, "Fix ceiling reached");
                return true;
            }
            return false;
        }

        // Branch already contains master tip: evaluate MergeGate G1-G5
        MergeGate.Evaluation eval = mergeGate.evaluate(candidate, prNumber, headSha);
        if (eval.allPassed()) {
            return performMerge(candidate, prNumber, branch, headSha, ctx);
        }

        return false;
    }

    private boolean performMerge(Candidate candidate, int prNumber, String branch, String headSha, OpContext ctx) {
        String bugDigits = candidate.bugId().startsWith("JDK-") ? candidate.bugId().substring(4) : candidate.bugId();
        String commitTitle = bugDigits + ": " + candidate.title();
        String commitMessage = bugDigits + ": " + candidate.title() + "\n\n"
                + "Backport of " + candidate.upstreamCommit() + "\n"
                + "JBS: " + candidate.bugId() + "\n\n"
                + "Assisted-by: IBM Bob";

        MergeResult result = gateway.mergePull(ctx, prNumber, headSha, commitTitle, commitMessage);
        if (result.status() == MergeResult.Status.MERGED) {
            String mergeCommitSha = result.mergeCommitSha().orElse(headSha);
            LOG.info("PR #" + prNumber + " (" + candidate.bugId() + ") merged cleanly into master as " + mergeCommitSha);

            // Record the merge, promote dependent candidates, close the candidate issue and delete the branch
            resultProcessor.recordMerged(candidate, mergeCommitSha);
            return true;
        }

        return false;
    }

    private void cancelActiveJobs(StateWriter writer, String bugId, String reason) {
        Instant now = clock.instant();
        for (Job job : writer.jobsOf(bugId)) {
            if (job.state().isActive()) {
                JobPatch patch = JobPatch.to(JobState.CANCELLED)
                        .setFinishedAt(now)
                        .setFailureReason(reason)
                        .clearContainerId()
                        .clearLeaseUntil()
                        .clearNotBefore();
                if (writer.transitionJob(job.jobId(), job.state(), patch)) {
                    writer.appendEvent(NewEvent.of(EventTypes.JOB_CANCELLED)
                            .bug(bugId)
                            .job(job.jobId())
                            .with("kind", job.kind().wire())
                            .with("attempt", job.attempt())
                            .with("reason", reason));
                }
            }
        }
    }
}
