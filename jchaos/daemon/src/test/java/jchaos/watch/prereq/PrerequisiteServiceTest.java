package jchaos.watch.prereq;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import jchaos.config.JchaosConfig;
import jchaos.fakes.TestConfig;
import jchaos.git.MirrorManager;
import jchaos.git.RepairReport;
import jchaos.git.UpstreamCommit;
import jchaos.git.Worktree;
import jchaos.git.WorktreeBase;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.result.JobResult;
import jchaos.store.Candidate;
import jchaos.store.CandidatePatch;
import jchaos.store.CandidatePrerequisite;
import jchaos.store.Durability;
import jchaos.store.Event;
import jchaos.store.EventTypes;
import jchaos.store.Job;
import jchaos.store.NewCandidate;
import jchaos.store.NewJob;
import jchaos.store.SqliteStateStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PrerequisiteServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-02T12:00:00Z");
    private static final String SHA1 = "1".repeat(40);
    private static final String SHA2 = "2".repeat(40);
    private static final String SHA3 = "3".repeat(40);

    @TempDir
    Path tmp;

    private SqliteStateStore store;
    private FakeMirror mirror;
    private JchaosConfig config;
    private PrerequisiteService service;

    @BeforeEach
    void setUp() {
        Path db = tmp.resolve("state.db");
        store = SqliteStateStore.open(db, Clock.fixed(T0, ZoneOffset.UTC));

        mirror = new FakeMirror();
        config = TestConfig.of(tmp);
        service = new PrerequisiteService(mirror, config);
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    void emptyReportedPrerequisitesClearsEdgesAndReturnsAllMerged() {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
            writer.insertCandidate(new NewCandidate("JDK-8000002", "Fix 2", SHA2));
            writer.addPrerequisite(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", SHA2));
        });

        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", List.of(), false));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.ALL_MERGED);
        assertThat(store.prerequisitesOf("JDK-8000001")).isEmpty();
    }

    @Test
    void prerequisiteAlreadyOnBaseIsDropped() {
        mirror.bugsOnBase.add("8000002");

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
        });

        List<JobResult.Prerequisite> reported = List.of(new JobResult.Prerequisite("JDK-8000002", Optional.of(SHA2)));

        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", reported, false));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.ALL_MERGED);
        assertThat(store.prerequisitesOf("JDK-8000001")).isEmpty();
    }

    @Test
    void unverifiedCommitReturnsUnresolved() {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
        });

        List<JobResult.Prerequisite> reported = List.of(new JobResult.Prerequisite("JDK-8000002", Optional.of(SHA2)));

        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", reported, false));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.UNRESOLVED);
        assertThat(resolution.failureReason()).contains("PREREQUISITE_UNRESOLVED (JDK-8000002)");
        assertThat(store.eventsByType(EventTypes.PREREQUISITE_UNRESOLVED, 0, 10))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.bugId()).contains("JDK-8000001");
                    assertThat(e.detailJson().orElseThrow())
                            .contains("\"prerequisite_bug_id\":\"JDK-8000002\"", "\"commit\":\"" + SHA2 + "\"");
                });
    }

    @Test
    void autoDiscoversCandidateAndInheritsSecurityFlag() {
        mirror.existingShas.add(SHA2);
        mirror.subjects.put(SHA2, "8000002: Prereq Title");

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
        });

        List<JobResult.Prerequisite> reported = List.of(new JobResult.Prerequisite("8000002", Optional.of(SHA2)));

        // dependent has dependentSecurity = true
        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", reported, true));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.BLOCKED);

        Optional<Candidate> prereq = store.candidate("JDK-8000002");
        assertThat(prereq).isPresent();
        assertThat(prereq.get().title()).isEqualTo("[backport] JDK-8000002: 8000002: Prereq Title");
        assertThat(prereq.get().security()).isTrue();
        assertThat(prereq.get().status()).isEqualTo(CandidateStatus.DISCOVERED);

        List<Event> events = store.eventsOf("JDK-8000002", 10);
        assertThat(events).anyMatch(e -> e.type().equals(EventTypes.CANDIDATE_CREATED));
    }

    @Test
    void resolvesAllMergedWhenPrerequisiteIsMerged() {
        mirror.existingShas.add(SHA2);
        mirror.subjects.put(SHA2, "8000002: Prereq Title");

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
            writer.insertCandidate(new NewCandidate("JDK-8000002", "Prereq 2", SHA2));
            writer.updateCandidate("JDK-8000002", Optional.empty(), CandidatePatch.status(CandidateStatus.MERGED));
        });

        List<JobResult.Prerequisite> reported = List.of(new JobResult.Prerequisite("JDK-8000002", Optional.of(SHA2)));

        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", reported, false));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.ALL_MERGED);
    }

    @Test
    void cycleDetectedReturnsCycle() {
        mirror.existingShas.add(SHA1);
        mirror.existingShas.add(SHA2);
        mirror.subjects.put(SHA1, "8000001: Fix 1");
        mirror.subjects.put(SHA2, "8000002: Fix 2");

        // Setup 8000002 -> 8000001 in DB
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
            writer.insertCandidate(new NewCandidate("JDK-8000002", "Fix 2", SHA2));
            writer.addPrerequisite(new CandidatePrerequisite("JDK-8000002", "JDK-8000001", SHA1));
        });

        // Now 8000001 attempts to add 8000002 as prerequisite
        List<JobResult.Prerequisite> reported = List.of(new JobResult.Prerequisite("JDK-8000002", Optional.of(SHA2)));

        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", reported, false));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.CYCLE);
    }

    @Test
    void depthExceededReturnsDepth() {
        // max depth is 5 by default
        mirror.existingShas.add(SHA1);
        mirror.existingShas.add(SHA2);
        mirror.subjects.put(SHA1, "8000001: Fix 1");
        mirror.subjects.put(SHA2, "8000002: Fix 2");

        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
            writer.insertCandidate(new NewCandidate("JDK-8000002", "Fix 2", SHA2));
            for (int i = 3; i <= 8; i++) {
                String sha = String.valueOf(i).repeat(40);
                mirror.existingShas.add(sha);
                mirror.subjects.put(sha, "800000" + i + ": Fix " + i);
                writer.insertCandidate(new NewCandidate("JDK-800000" + i, "Fix " + i, sha));
                writer.addPrerequisite(new CandidatePrerequisite("JDK-800000" + (i - 1), "JDK-800000" + i, sha));
            }
        });

        // Chain 2 -> 3 -> 4 -> 5 -> 6 -> 7 -> 8 has depth 6 > 5
        List<JobResult.Prerequisite> reported = List.of(new JobResult.Prerequisite("JDK-8000002", Optional.of(SHA2)));

        PrerequisiteResolution resolution = store.write(Durability.NORMAL, writer ->
                service.resolvePrerequisites(writer, "JDK-8000001", reported, false));

        assertThat(resolution.status()).isEqualTo(PrerequisiteResolution.Status.DEPTH);
    }

    @Test
    void promotesBlockedDependentsOnMerge() {
        store.run(Durability.NORMAL, writer -> {
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
            writer.insertCandidate(new NewCandidate("JDK-8000002", "Fix 2", SHA2));
            writer.updateCandidate("JDK-8000001", Optional.empty(), CandidatePatch.status(CandidateStatus.BLOCKED));
            writer.updateCandidate("JDK-8000002", Optional.empty(), CandidatePatch.status(CandidateStatus.MERGED));
            writer.addPrerequisite(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", SHA2));
        });

        List<String> promoted = store.write(Durability.NORMAL, writer ->
                service.promoteDependentsOnMerge(writer, "JDK-8000002"));

        assertThat(promoted).containsExactly("JDK-8000001");

        Optional<Candidate> cand = store.candidate("JDK-8000001");
        assertThat(cand).isPresent();
        assertThat(cand.get().status()).isEqualTo(CandidateStatus.QUEUED);
        assertThat(cand.get().prerequisiteEpoch()).isEqualTo(1);
    }

    @Test
    void cascadesFailureToTransitiveDependentsAndCancelsActiveJobs() {
        store.run(Durability.NORMAL, writer -> {
            // Root prereq: 8000003
            // Direct dep: 8000002
            // Indirect dep: 8000001
            writer.insertCandidate(new NewCandidate("JDK-8000001", "Fix 1", SHA1));
            writer.insertCandidate(new NewCandidate("JDK-8000002", "Fix 2", SHA2));
            writer.insertCandidate(new NewCandidate("JDK-8000003", "Fix 3", SHA3));

            writer.updateCandidate("JDK-8000001", Optional.empty(), CandidatePatch.status(CandidateStatus.QUEUED));
            writer.updateCandidate("JDK-8000002", Optional.empty(), CandidatePatch.status(CandidateStatus.BLOCKED));
            writer.updateCandidate("JDK-8000003", Optional.empty(), CandidatePatch.status(CandidateStatus.FAILED));

            writer.addPrerequisite(new CandidatePrerequisite("JDK-8000001", "JDK-8000002", SHA2));
            writer.addPrerequisite(new CandidatePrerequisite("JDK-8000002", "JDK-8000003", SHA3));

            writer.insertJob(new NewJob("01HZ0000000000000000000001", "JDK-8000001", JobKind.AUTHOR, "fp1", 1));
        });

        List<String> cascaded = store.write(Durability.NORMAL, writer ->
                service.cascadeFailure(writer, "JDK-8000003"));

        assertThat(cascaded).containsExactly("JDK-8000002", "JDK-8000001");

        Optional<Candidate> dep1 = store.candidate("JDK-8000001");
        assertThat(dep1).isPresent();
        assertThat(dep1.get().status()).isEqualTo(CandidateStatus.FAILED);
        assertThat(dep1.get().failureReason()).contains("PREREQUISITE_FAILED (JDK-8000003)");

        Optional<Candidate> dep2 = store.candidate("JDK-8000002");
        assertThat(dep2).isPresent();
        assertThat(dep2.get().status()).isEqualTo(CandidateStatus.FAILED);
        assertThat(dep2.get().failureReason()).contains("PREREQUISITE_FAILED (JDK-8000003)");

        Optional<Job> job = store.job("01HZ0000000000000000000001");
        assertThat(job).isPresent();
        assertThat(job.get().state()).isEqualTo(JobState.CANCELLED);
        assertThat(job.get().failureReason()).contains("prerequisite failed");
    }

    private static class FakeMirror implements MirrorManager {
        final Set<String> bugsOnBase = new HashSet<>();
        final Set<String> existingShas = new HashSet<>();
        final Map<String, String> subjects = new HashMap<>();

        @Override
        public void ensureMirror() {}

        @Override
        public void fetchOrigin() {}

        @Override
        public void fetchUpstream() {}

        @Override
        public RepairReport repair() {
            return new RepairReport(0, true, List.of(), false);
        }

        @Override
        public long freeBytes() {
            return 100_000_000_000L;
        }

        @Override
        public void gc() {}

        @Override
        public String originBase() {
            return "refs/heads/master";
        }

        @Override
        public Optional<String> resolve(String ref) {
            return Optional.empty();
        }

        @Override
        public boolean exists(String sha) {
            return existingShas.contains(sha);
        }

        @Override
        public boolean isAncestor(String ancestor, String descendant) {
            return false;
        }

        @Override
        public List<UpstreamCommit> commitsBetween(Optional<String> since, String until) {
            return List.of();
        }

        @Override
        public List<UpstreamCommit> commitsSince(Instant since, String until) {
            return List.of();
        }

        @Override
        public Optional<UpstreamCommit> findUpstreamCommitByBug(String bugId) {
            return Optional.empty();
        }

        @Override
        public boolean bugOnBase(String bugId, String ref) {
            return bugsOnBase.contains(bugId);
        }

        @Override
        public Optional<String> showFile(String ref, String path) {
            return Optional.empty();
        }

        @Override
        public List<String> changedPaths(String sha) {
            return List.of();
        }

        @Override
        public List<String> changedPaths(String base, String head) {
            return List.of();
        }

        @Override
        public List<String> addedLines(String base, String head) {
            return List.of();
        }

        @Override
        public List<String> parents(String sha) {
            return List.of();
        }

        @Override
        public boolean isEmptyCommit(String sha) {
            return false;
        }

        @Override
        public Optional<String> subject(String sha) {
            return Optional.ofNullable(subjects.get(sha));
        }

        @Override
        public boolean checkCleanMerge(String headSha, String baseRef) {
            return true;
        }

        @Override
        public String createEmptyCommit(String parentSha, String message) {
            return parentSha;
        }

        @Override
        public String createFileEditCommit(String parentSha, Map<String, String> newContents, String message) {
            return parentSha;
        }

        @Override
        public void createAnnotatedTag(String name, String targetSha, String message) {}

        @Override
        public void deleteLocalBranch(String name) {}

        @Override
        public Worktree createWorktree(String jobId, WorktreeBase base) {
            return new Worktree(jobId, Path.of("/tmp/wt/" + jobId), "sha", List.of());
        }

        @Override
        public void removeWorktree(String jobId) {}

        @Override
        public List<String> listWorktrees() {
            return List.of();
        }
    }
}
