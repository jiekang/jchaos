package jchaos.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import jchaos.fakes.WireMockGitHub;
import jchaos.github.GitHubAuthException;
import jchaos.model.CandidateStatus;
import jchaos.store.Candidate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CiEvidenceServiceTest extends CiEvidenceTestBase {

    private CiEvidenceStore evidence;
    private CiEvidenceService service;
    private Candidate candidate;

    @BeforeEach
    void openService() {
        evidence = new CiEvidenceStore(config);
        service = new CiEvidenceService(store, config, new CiEvidenceCollector(gateway, config), evidence);
        candidate = openCandidate();
        stubFailedRun();
        github.completed(100);
    }

    /** Rebuilds the service after {@link #configure}. */
    private void reconfigure(Map<String, String> overrides) {
        configure(overrides);
        evidence = new CiEvidenceStore(config);
        service = new CiEvidenceService(store, config, new CiEvidenceCollector(gateway, config), evidence);
    }

    private Path directory() {
        return evidence.directory(PR, HEAD, RUN);
    }

    private static String mode(Path path) throws IOException {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
    }

    // ---- the private copy

    @Test
    void thePrivateCopyIsWrittenFirstWithTheRightModesAndNothingElseIsLeft() throws IOException {
        assertThat(service.ensureEvidence(candidate, failedRun())).isTrue();

        assertThat(directory()).isEqualTo(home.resolve("ci-evidence").resolve(PR + "-" + HEAD + "-" + RUN));
        assertThat(mode(home.resolve("ci-evidence"))).isEqualTo("rwx------");
        assertThat(mode(directory())).isEqualTo("rwx------");
        for (String name : List.of("ci-failure.log", "ci-run.json", "ci-history.json")) {
            assertThat(mode(directory().resolve(name))).isEqualTo("rw-------");
        }
        try (Stream<Path> list = Files.list(directory())) {
            assertThat(list.map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrder("ci-failure.log", "ci-run.json", "ci-history.json");
        }
        String log = Files.readString(directory().resolve("ci-failure.log"));
        assertThat(CiFailureLog.section(log, LINUX)).contains("linux: java.lang.AssertionError in LinuxTest\n");
        assertThat(evidence.isComplete(PR, HEAD, RUN)).isTrue();
        assertThat(evidence.privateFailureLog(PR, HEAD, RUN)).contains(log);
    }

    @Test
    void aSecondCallDoesNotReadGitHubAgain() throws IOException {
        assertThat(service.ensureEvidence(candidate, failedRun())).isTrue();
        byte[] first = Files.readAllBytes(directory().resolve("ci-failure.log"));
        github.resetRequests();

        assertThat(service.ensureEvidence(candidate, failedRun())).isTrue();

        assertThat(github.requests()).isZero();
        assertThat(Files.readAllBytes(directory().resolve("ci-failure.log"))).isEqualTo(first);
    }

    @Test
    void aGitHubErrorLeavesNothingForTheLaunchToUse() {
        github.json(WireMockGitHub.REPO + "/actions/jobs/4003/logs", 500, "");

        assertThat(service.ensureEvidence(candidate, failedRun())).isFalse();

        assertThat(evidence.isComplete(PR, HEAD, RUN)).isFalse();
        assertThat(evidence.launchFiles(PR, HEAD, RUN)).isEmpty();
        assertThat(evidence.entries()).isEmpty();
    }

    @Test
    void theNextCallAfterAGitHubErrorCollectsTheEvidence() {
        github.json(WireMockGitHub.REPO + "/actions/jobs/4003/logs", 500, "");
        assertThat(service.ensureEvidence(candidate, failedRun())).isFalse();
        github.log(4003, "windows: timeout in WindowsTest\n");

        assertThat(service.ensureEvidence(candidate, failedRun())).isTrue();

        assertThat(evidence.isComplete(PR, HEAD, RUN)).isTrue();
    }

    @Test
    void anAuthenticationFailureIsLeftToTheWatchCycle() {
        github.json(WireMockGitHub.REPO + "/actions/jobs/4003/logs", 401, "{\"message\":\"Bad credentials\"}");

        assertThatThrownBy(() -> service.ensureEvidence(candidate, failedRun())).isInstanceOf(GitHubAuthException.class);
        assertThat(evidence.entries()).isEmpty();
    }

    @Test
    void aFailedBuildJobIsNotAssessedAndNothingIsRead() {
        github.resetRequests();

        assertThat(service.ensureEvidence(candidate, failedRun("[\"build-linux-x64\"]"))).isFalse();
        assertThat(service.ensureEvidence(candidate, failedRun("[\"build-linux-x64\",\"" + LINUX + "\"]"))).isFalse();

        assertThat(github.requests()).isZero();
        assertThat(evidence.entries()).isEmpty();
        assertThat(CiEvidenceService.assessable(failedRun("[\"build-linux-x64\"]"))).isFalse();
        assertThat(CiEvidenceService.assessable(failedRun())).isTrue();
    }
    @Test
    void jobNamesOfReusableWorkflowsAreClassified() {
        assertThat(CiEvidenceService.assessable(failedRun("[\"macos-x64 / test (hs/tier1 serviceability)\"]"))).isTrue();
        assertThat(CiEvidenceService.assessable(failedRun("[\"macos-x64 / build (debug)\"]"))).isFalse();
        assertThat(CiEvidenceService.assessable(
                failedRun("[\"macos-x64 / build (debug)\",\"macos-x64 / test (hs/tier1 gc)\"]"))).isFalse();
    }



    @Test
    void aRunThatDidNotFailIsNotAssessed() {
        assertThat(CiEvidenceService.assessable(new jchaos.store.CiRun(
                        PR, HEAD, java.util.OptionalLong.of(RUN), Optional.of(BASE), Optional.of("completed"),
                        Optional.of("cancelled"), Optional.of("[\"" + LINUX + "\"]"), NOW)))
                .isFalse();
        assertThat(CiEvidenceService.assessable(new jchaos.store.CiRun(
                        PR, HEAD, java.util.OptionalLong.empty(), Optional.of(BASE), Optional.of("completed"),
                        Optional.of("failure"), Optional.of("[\"" + LINUX + "\"]"), NOW)))
                .isFalse();
        assertThat(CiEvidenceService.assessable(new jchaos.store.CiRun(
                        PR, HEAD, java.util.OptionalLong.of(RUN), Optional.of(BASE), Optional.of("in_progress"),
                        Optional.empty(), Optional.of("[\"" + LINUX + "\"]"), NOW)))
                .isFalse();
    }

    @Test
    void nothingIsCollectedWhileTheWaiverIsDisabled() {
        reconfigure(Map.of("jchaos.ci.waiver.enabled", "false"));
        github.resetRequests();

        assertThat(service.ensureEvidence(candidate, failedRun())).isFalse();

        assertThat(github.requests()).isZero();
        assertThat(evidence.entries()).isEmpty();
    }

    // ---- what the launch copies

    @Test
    void theLaunchFilesAreTheThreePrivateFilesByName() throws IOException {
        service.ensureEvidence(candidate, failedRun());

        Map<String, String> files = evidence.launchFiles(PR, HEAD, RUN).orElseThrow();

        assertThat(files.keySet()).containsExactly("ci-failure.log", "ci-run.json", "ci-history.json");
        for (Map.Entry<String, String> file : files.entrySet()) {
            assertThat(file.getValue()).isEqualTo(Files.readString(directory().resolve(file.getKey())));
        }
    }

    @Test
    void thereAreNoLaunchFilesUnlessAllThreeAreThere() throws IOException {
        service.ensureEvidence(candidate, failedRun());
        Files.delete(directory().resolve("ci-history.json"));

        assertThat(evidence.launchFiles(PR, HEAD, RUN)).isEmpty();
        assertThat(evidence.isComplete(PR, HEAD, RUN)).isFalse();
        assertThat(evidence.privateFailureLog(PR, HEAD, RUN)).isPresent();
    }

    @Test
    void aLinkInPlaceOfAFileIsNotFollowed() throws IOException {
        service.ensureEvidence(candidate, failedRun());
        Path outside = Files.writeString(home.resolve("outside.txt"), "secret", StandardCharsets.UTF_8);
        Files.delete(directory().resolve("ci-failure.log"));
        Files.createSymbolicLink(directory().resolve("ci-failure.log"), outside);

        assertThat(evidence.privateFailureLog(PR, HEAD, RUN)).isEmpty();
        assertThat(evidence.launchFiles(PR, HEAD, RUN)).isEmpty();
        assertThat(evidence.isComplete(PR, HEAD, RUN)).isFalse();
    }

    @Test
    void aFileThatIsNotUtf8IsNotUsed() throws IOException {
        service.ensureEvidence(candidate, failedRun());
        Files.write(directory().resolve("ci-failure.log"), new byte[] {(byte) 0xff, (byte) 0xfe, 'x'});

        assertThat(evidence.privateFailureLog(PR, HEAD, RUN)).isEmpty();
    }

    @Test
    void theDirectoryNameRefusesAnythingButAPrAHeadAndARun() {
        assertThatThrownBy(() -> evidence.directory(PR, "../x", RUN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evidence.directory(0, HEAD, RUN)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> evidence.directory(PR, HEAD, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    // ---- cleanup

    @Test
    void cleanupDeletesTheEvidenceWhenThePrIsMerged() {
        service.ensureEvidence(candidate, failedRun());

        assertThat(service.cleanup()).isZero(); // still open
        assertThat(directory()).exists();

        setStatus(CandidateStatus.MERGED);

        assertThat(service.cleanup()).isEqualTo(1);
        assertThat(directory()).doesNotExist();
    }

    @Test
    void cleanupDeletesTheEvidenceWhenThePrIsClosed() {
        service.ensureEvidence(candidate, failedRun());
        setStatus(CandidateStatus.CLOSED);

        assertThat(service.cleanup()).isEqualTo(1);
        assertThat(directory()).doesNotExist();
    }

    @Test
    void cleanupKeepsTheEvidenceOfAnOpenPrWhateverItsStatusInTheLifecycle() {
        service.ensureEvidence(candidate, failedRun());

        for (CandidateStatus status :
                List.of(CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING, CandidateStatus.FIXING, CandidateStatus.MERGING)) {
            setStatus(status);
            assertThat(service.cleanup()).isZero();
            assertThat(directory()).exists();
        }
    }

    @Test
    void cleanupDeletesTheEvidenceOfAPrWithoutACandidate() throws IOException {
        PrivateFilesHelper.createDirectory(evidence.directory(99, HEAD, 5));

        assertThat(service.cleanup()).isEqualTo(1);
        assertThat(evidence.entries()).isEmpty();
    }

    @Test
    void cleanupIgnoresWhatIsNotAnEvidenceDirectory() throws IOException {
        Files.createDirectories(evidence.root().resolve("notes"));
        Files.writeString(evidence.root().resolve("12-readme"), "x");

        assertThat(service.cleanup()).isZero();
        assertThat(evidence.root().resolve("notes")).exists();
        assertThat(evidence.root().resolve("12-readme")).exists();
    }

    @Test
    void deleteForPrDeletesEveryHeadAndRunOfThePrAndNoOther() throws IOException {
        PrivateFilesHelper.createDirectory(evidence.directory(PR, HEAD, RUN));
        PrivateFilesHelper.createDirectory(evidence.directory(PR, "2".repeat(40), 988));
        PrivateFilesHelper.createDirectory(evidence.directory(13, HEAD, 989));

        assertThat(evidence.deleteForPr(PR)).isEqualTo(2);

        assertThat(evidence.entries()).extracting(CiEvidenceStore.Entry::prNumber).containsExactly(13);
    }

    /** Creates an evidence directory with one file. */
    private static final class PrivateFilesHelper {
        static void createDirectory(Path directory) throws IOException {
            jchaos.config.PrivateFiles.createDirectories(directory);
            Files.writeString(directory.resolve("ci-failure.log"), "x");
        }
    }
}
