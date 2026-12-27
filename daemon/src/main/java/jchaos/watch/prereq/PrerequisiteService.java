package jchaos.watch.prereq;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.git.MirrorManager;
import jchaos.git.UpstreamCommit;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.result.JobResult;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.JobPatch;
import jchaos.store.NewCandidate;
import jchaos.store.NewEvent;
import jchaos.store.StateWriter;

/**
 * Manages the prerequisite graph, verification, auto-discovery, promotion on merge,
 * and cascading failure propagation (architecture 5.3.1).
 */
@ApplicationScoped
public class PrerequisiteService {

    private final MirrorManager mirror;
    private final JchaosConfig config;

    @Inject
    public PrerequisiteService(MirrorManager mirror, JchaosConfig config) {
        this.mirror = mirror;
        this.config = config;
    }

    /**
     * Verifies, records, and resolves reported prerequisites for a dependent candidate.
     *
     * @param writer            the active SQLite transaction
     * @param dependentBugId    the dependent candidate
     * @param reported          the prerequisite list from result.json
     * @param dependentSecurity whether the dependent candidate has the cpu-security flag
     * @return the resolution outcome
     */
    public PrerequisiteResolution resolvePrerequisites(
            StateWriter writer,
            String dependentBugId,
            List<JobResult.Prerequisite> reported,
            boolean dependentSecurity) {
        if (reported == null || reported.isEmpty()) {
            writer.removePrerequisites(dependentBugId);
            return PrerequisiteResolution.allMerged(List.of());
        }

        List<CandidatePrerequisite> verifiedEdges = new ArrayList<>();
        Set<String> tentativePrereqBugIds = new LinkedHashSet<>();

        for (JobResult.Prerequisite req : reported) {
            String prereqBugId = normalizeBugId(req.bugId());
            String digits = bugDigits(prereqBugId);

            // If already merged on master, drop from prerequisite graph
            if (mirror.bugOnBase(digits, mirror.originBase())) {
                continue;
            }

            // Verify commit
            Optional<String> verifiedCommit = verifyCommit(digits, req.commit());
            if (verifiedCommit.isEmpty()) {
                writer.appendEvent(new NewEvent(
                        EventTypes.PREREQUISITE_UNRESOLVED,
                        Optional.of(dependentBugId),
                        Optional.empty(),
                        Map.of("prerequisite_bug_id", prereqBugId, "commit", req.commit().orElse(""))));
                return PrerequisiteResolution.unresolved(prereqBugId);
            }
            String commitSha = verifiedCommit.get();

            // Auto-discovery if not in SQLite candidates table
            Optional<Candidate> existing = writer.candidate(prereqBugId);
            if (existing.isEmpty()) {
                String subject = mirror.subject(commitSha).orElse(prereqBugId);
                String title = "[backport] " + prereqBugId + ": " + subject;
                writer.insertCandidate(new NewCandidate(prereqBugId, title, commitSha));
                if (dependentSecurity) {
                    writer.updateCandidate(prereqBugId, Optional.empty(), CandidatePatch.create().setSecurity(true));
                }
                writer.appendEvent(new NewEvent(
                        EventTypes.CANDIDATE_CREATED,
                        Optional.of(prereqBugId),
                        Optional.empty(),
                        Map.of("upstream_commit", commitSha, "source", "prerequisite")));
            } else if (dependentSecurity && !existing.get().security()) {
                // Inherit cpu-security flag
                writer.updateCandidate(
                        prereqBugId,
                        Optional.empty(),
                        CandidatePatch.create().setSecurity(true));
            }

            // Cycle check
            if (PrerequisiteGraph.wouldCreateCycle(dependentBugId, prereqBugId, writer::prerequisitesOf)) {
                return PrerequisiteResolution.cycle();
            }

            tentativePrereqBugIds.add(prereqBugId);
            verifiedEdges.add(new CandidatePrerequisite(dependentBugId, prereqBugId, commitSha));
        }

        // Depth check
        int maxDepth = config.limits().maxPrerequisiteDepth();
        if (PrerequisiteGraph.maxChainDepth(dependentBugId, tentativePrereqBugIds, writer::prerequisitesOf) > maxDepth) {
            return PrerequisiteResolution.depth();
        }

        // Persist verified edges
        writer.removePrerequisites(dependentBugId);
        for (CandidatePrerequisite edge : verifiedEdges) {
            writer.addPrerequisite(edge);
            writer.appendEvent(new NewEvent(
                    EventTypes.PREREQUISITE_ADDED,
                    Optional.of(dependentBugId),
                    Optional.empty(),
                    Map.of("prerequisite_bug_id", edge.prerequisiteBugId(), "commit", edge.prerequisiteCommit())));
        }

        if (verifiedEdges.isEmpty()) {
            return PrerequisiteResolution.allMerged(List.of());
        }

        // Check if all prerequisites are merged
        boolean allMerged = true;
        for (CandidatePrerequisite edge : verifiedEdges) {
            Optional<Candidate> c = writer.candidate(edge.prerequisiteBugId());
            if (c.isEmpty() || c.get().status() != CandidateStatus.MERGED) {
                allMerged = false;
                break;
            }
        }

        if (allMerged) {
            return PrerequisiteResolution.allMerged(verifiedEdges);
        } else {
            return PrerequisiteResolution.blocked(verifiedEdges);
        }
    }

    /**
     * Promotes blocked dependent candidates whose prerequisites are all merged now.
     *
     * @param writer      the active transaction
     * @param mergedBugId the candidate that just reached MERGED status
     * @return the list of promoted dependent candidate bug IDs
     */
    public List<String> promoteDependentsOnMerge(StateWriter writer, String mergedBugId) {
        List<CandidatePrerequisite> directDependents = writer.dependentsOf(mergedBugId);
        List<String> promoted = new ArrayList<>();

        for (CandidatePrerequisite depEdge : directDependents) {
            String depBugId = depEdge.bugId();
            Optional<Candidate> depCand = writer.candidate(depBugId);
            if (depCand.isPresent() && depCand.get().status() == CandidateStatus.BLOCKED) {
                List<CandidatePrerequisite> prereqs = writer.prerequisitesOf(depBugId);
                boolean allMerged = prereqs.stream().allMatch(p -> {
                    Optional<Candidate> c = writer.candidate(p.prerequisiteBugId());
                    return c.isPresent() && c.get().status() == CandidateStatus.MERGED;
                });

                if (allMerged) {
                    int nextEpoch = depCand.get().prerequisiteEpoch() + 1;
                    writer.updateCandidate(
                            depBugId,
                            Optional.of(CandidateStatus.BLOCKED),
                            CandidatePatch.status(CandidateStatus.QUEUED).setPrerequisiteEpoch(nextEpoch));
                    writer.appendEvent(new NewEvent(
                            EventTypes.STATUS_CHANGED,
                            Optional.of(depBugId),
                            Optional.empty(),
                            Map.of("from", CandidateStatus.BLOCKED.wire(), "to", CandidateStatus.QUEUED.wire(), "reason", "prerequisites_merged", "prerequisite_epoch", String.valueOf(nextEpoch))));
                    promoted.add(depBugId);
                }
            }
        }
        return List.copyOf(promoted);
    }

    /**
     * Cascades terminal failure to all direct and transitive dependent candidates.
     *
     * @param writer      the active transaction
     * @param failedBugId the candidate that reached a terminal failure state (FAILED, EXCLUDED, CLOSED)
     * @return the list of cascaded failed dependent candidate bug IDs
     */
    public List<String> cascadeFailure(StateWriter writer, String failedBugId) {
        List<String> transitive = PrerequisiteGraph.collectTransitiveDependents(failedBugId, writer::dependentsOf);
        List<String> cascaded = new ArrayList<>();

        for (String depBugId : transitive) {
            Optional<Candidate> depCand = writer.candidate(depBugId);
            if (depCand.isPresent() && !depCand.get().status().isTerminal()) {
                String reason = "PREREQUISITE_FAILED (" + failedBugId + ")";
                CandidateStatus fromStatus = depCand.get().status();
                writer.updateCandidate(
                        depBugId,
                        Optional.of(fromStatus),
                        CandidatePatch.status(CandidateStatus.FAILED).setFailureReason(reason));

                for (JobKind kind : JobKind.values()) {
                    Optional<Job> active = writer.activeJob(depBugId, kind);
                    if (active.isPresent()) {
                        writer.transitionJob(
                                active.get().jobId(),
                                active.get().state(),
                                JobPatch.to(JobState.CANCELLED).setFailureReason("prerequisite failed"));
                        writer.appendEvent(new NewEvent(
                                EventTypes.JOB_CANCELLED,
                                Optional.of(depBugId),
                                Optional.of(active.get().jobId()),
                                Map.of("kind", active.get().kind().wire(), "attempt", String.valueOf(active.get().attempt()), "failure_reason", "prerequisite failed")));
                    }
                }

                writer.appendEvent(new NewEvent(
                        EventTypes.STATUS_CHANGED,
                        Optional.of(depBugId),
                        Optional.empty(),
                        Map.of("from", fromStatus.wire(), "to", CandidateStatus.FAILED.wire(), "reason", reason)));
                cascaded.add(depBugId);
            }
        }
        return List.copyOf(cascaded);
    }

    private Optional<String> verifyCommit(String digits, Optional<String> commitOpt) {
        if (commitOpt.isPresent()) {
            String sha = commitOpt.get();
            if (mirror.exists(sha)) {
                Optional<String> subj = mirror.subject(sha);
                if (subj.isPresent() && subj.get().startsWith(digits + ":")) {
                    return Optional.of(sha);
                }
            }
        }
        // Fallback to upstream grep
        return mirror.findUpstreamCommitByBug(digits).map(UpstreamCommit::sha);
    }

    private static String normalizeBugId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("bug ID must not be blank");
        }
        String clean = raw.trim();
        return clean.startsWith("JDK-") ? clean : "JDK-" + clean;
    }

    private static String bugDigits(String bugId) {
        return bugId.startsWith("JDK-") ? bugId.substring(4) : bugId;
    }
}
