package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.fakes.TestConfig;
import jchaos.git.MirrorManager;
import jchaos.git.RepairReport;
import jchaos.git.UpstreamCommit;
import jchaos.git.Worktree;
import jchaos.git.WorktreeBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MasterSeedCheckTest {

    @TempDir
    Path home;

    private JchaosConfig config;
    private FakeMirror mirror;
    private MasterSeedCheck check;

    @BeforeEach
    void setUp() {
        config = TestConfig.of(home);
        mirror = new FakeMirror();
        check = new MasterSeedCheck(config, mirror);
    }

    @Test
    void isSkippedWhenMirrorDirectoryDoesNotExist() {
        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.SKIPPED);
        assertThat(result.message()).contains("no mirror yet at");
    }

    @Test
    void isSkippedWhenMirrorHasNotFetchedBaseBranch() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve("mirror.git"));
        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.SKIPPED);
        assertThat(result.message()).contains("mirror has not fetched");
    }

    @Test
    void failsWhenWorkflowFileIsMissing() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve("mirror.git"));
        mirror.refs.put("refs/remotes/origin/master", "commit123");
        mirror.files.put("commit123:make/autoconf/version-numbers", """
                DEFAULT_VERSION_FEATURE=11
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=34
                DEFAULT_VERSION_DATE=2027-01-19
                """);

        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains(".github/workflows/main.yml is missing");
    }

    @Test
    void failsWhenVersionNumbersFileIsMissing() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve("mirror.git"));
        mirror.refs.put("refs/remotes/origin/master", "commit123");
        mirror.files.put("commit123:.github/workflows/main.yml", "name: CI\n");

        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("make/autoconf/version-numbers is missing");
    }

    @Test
    void failsWhenVersionNumbersCannotBeParsed() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve("mirror.git"));
        mirror.refs.put("refs/remotes/origin/master", "commit123");
        mirror.files.put("commit123:.github/workflows/main.yml", "name: CI\n");
        mirror.files.put("commit123:make/autoconf/version-numbers", "invalid content");

        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("cannot be parsed");
    }

    @Test
    void failsWhenFeatureOrInterimVersionDoesNotMatch() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve("mirror.git"));
        mirror.refs.put("refs/remotes/origin/master", "commit123");
        mirror.files.put("commit123:.github/workflows/main.yml", "name: CI\n");
        mirror.files.put("commit123:make/autoconf/version-numbers", """
                DEFAULT_VERSION_FEATURE=17
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=34
                DEFAULT_VERSION_DATE=2027-01-19
                """);

        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).contains("does not match expected");
    }

    @Test
    void passesWhenWorkflowAndVersionNumbersArePresentAndValid() throws Exception {
        java.nio.file.Files.createDirectories(home.resolve("mirror.git"));
        mirror.refs.put("refs/remotes/origin/master", "commit123");
        mirror.files.put("commit123:.github/workflows/main.yml", "name: CI\n");
        mirror.files.put("commit123:make/autoconf/version-numbers", """
                DEFAULT_VERSION_FEATURE=11
                DEFAULT_VERSION_INTERIM=0
                DEFAULT_VERSION_UPDATE=34
                DEFAULT_VERSION_DATE=2027-01-19
                """);

        DoctorCheck.Result result = check.run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(result.message()).contains("master has main.yml and 11.0.34 (2027-01-19)");
    }

    private static class FakeMirror implements MirrorManager {
        final Map<String, String> refs = new HashMap<>();
        final Map<String, String> files = new HashMap<>();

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
            return "refs/remotes/origin/master";
        }

        @Override
        public Optional<String> resolve(String ref) {
            return Optional.ofNullable(refs.get(ref));
        }

        @Override
        public boolean exists(String sha) {
            return refs.containsValue(sha);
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
            return false;
        }

        @Override
        public Optional<String> showFile(String ref, String path) {
            return Optional.ofNullable(files.get(ref + ":" + path));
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
            return Optional.empty();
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
