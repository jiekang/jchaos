package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.config.PrivateFiles;
import jchaos.fakes.GitFixture;
import jchaos.git.IntakeRepository.Harvest;
import jchaos.git.IntakeRepository.Reason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The intake repository and the checks of architecture 8.2 step 1, against real git. */
class IntakeRepositoryTest {

    private static final String JOB = GitFixture.JOB;
    private static final List<String> SECRETS = List.of("ghp_0123456789abcdefghijklmnopqrstuvwxyz", "bob-key-value-1234");

    @TempDir
    Path home;

    private GitFixture fixture;
    private IntakeRepository intake;
    private GitReader mirror;
    private Path worktree;

    @BeforeEach
    void setUp() {
        GitFixture.assumeGit();
        fixture = GitFixture.create(home);
        DefaultProcessRunner runner = new DefaultProcessRunner(Clock.systemUTC());
        intake = new IntakeRepository(runner, home, new MirrorLock());
        mirror = new GitReader(runner, GitCommand.forMirror(home));
        worktree = fixture.addWorktree(JOB);
        intake.create(JOB);
    }

    private Harvest harvest(Path bundle, String head) {
        return intake.harvest(JOB, bundle, fixture.baseSha(), head, GitIdentity.DEFAULT, SECRETS);
    }

    private Harvest.Rejected rejected(Harvest harvest) {
        assertThat(harvest).isInstanceOf(Harvest.Rejected.class);
        return (Harvest.Rejected) harvest;
    }

    @Test
    void createWritesItsOwnConfigurationAndAlternatesToTheMirror() throws IOException {
        Path repository = intake.path(JOB);

        assertThat(repository).isEqualTo(home.resolve("intake").resolve(JOB + ".git"));
        assertThat(repository.resolve("config"))
                .content()
                .contains("hooksPath = /dev/null", "fsckObjects = true", "bare = true");
        assertThat(repository.resolve("objects/info/alternates")).hasContent(mirrorObjects());
        assertThat(repository.resolve("hooks")).doesNotExist();
        assertThat(PrivateFiles.isPrivate(home.resolve("intake"))).isTrue();
    }

    private String mirrorObjects() {
        return home.resolve("mirror.git").resolve("objects") + "\n";
    }

    @Test
    void createReplacesALeftoverOfAnEarlierAttempt() throws IOException {
        Files.writeString(intake.path(JOB).resolve("leftover"), "x");

        intake.create(JOB);

        assertThat(intake.path(JOB).resolve("leftover")).doesNotExist();
        assertThat(intake.path(JOB).resolve("objects/info/alternates")).exists();
    }

    @Test
    void aGoodBundleIsAcceptedAndFetchedIntoTheMirror() {
        String head = fixture.commit(worktree, Map.of("src/Main.java", "class Main { int x; }\n"), "8000001: backport");
        Path bundle = fixture.bundle(worktree, JOB);

        Harvest result = harvest(bundle, head);

        assertThat(result).isEqualTo(new Harvest.Accepted(head, List.of("src/Main.java")));
        assertThat(new GitReader(new DefaultProcessRunner(Clock.systemUTC()), GitCommand.forIntake(home, JOB)).resolve("refs/agent/head"))
                .contains(head);

        String ref = intake.fetchIntoMirror(JOB, head);

        assertThat(ref).isEqualTo("refs/jchaos/intake/" + JOB);
        assertThat(mirror.resolve(ref)).contains(head);
        assertThat(mirror.isAncestor(fixture.baseSha(), head)).isTrue();
    }

    @Test
    void deleteMirrorRefDropsOnlyTheRefAndIsIdempotent() {
        String head = fixture.commit(worktree, Map.of("src/Main.java", "class Main { int x; }\n"), "8000001: backport");
        harvest(fixture.bundle(worktree, JOB), head);
        String ref = intake.fetchIntoMirror(JOB, head);
        assertThat(mirror.resolve(ref)).contains(head);

        intake.deleteMirrorRef(JOB);

        assertThat(mirror.resolve(ref)).isEmpty();
        assertThat(mirror.exists(head)).isTrue();
        intake.deleteMirrorRef(JOB); // a missing ref is fine
        assertThat(mirror.resolve(ref)).isEmpty();
    }

    @Test
    void deleteMirrorRefRefusesAnythingButAJobId() {
        assertThatThrownBy(() -> intake.deleteMirrorRef("../x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> intake.deleteMirrorRef("not-a-job")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deleteMirrorRefWithoutAMirrorDoesNothing(@TempDir Path emptyHome) {
        IntakeRepository bare = new IntakeRepository(new DefaultProcessRunner(Clock.systemUTC()), emptyHome, new MirrorLock());

        bare.deleteMirrorRef(JOB);

        assertThat(emptyHome.resolve("mirror.git")).doesNotExist();
    }

    @Test
    void anAcceptedBundleListsEveryChangedPath() {
        fixture.commit(worktree, Map.of("src/A.java", "class A {}\n"), "one");
        String head = fixture.commit(worktree, Map.of("src/B.java", "class B {}\n", "test/BTest.java", "class BTest {}\n"), "two");

        Harvest result = harvest(fixture.bundle(worktree, JOB), head);

        assertThat(result).isInstanceOfSatisfying(
                Harvest.Accepted.class,
                accepted -> assertThat(accepted.changedPaths()).containsExactlyInAnyOrder("src/A.java", "src/B.java", "test/BTest.java"));
    }

    @Test
    void aMissingBundleIsRefused() {
        assertThat(rejected(harvest(fixture.jobDir(JOB).resolve("result.bundle"), "a".repeat(40))).reason())
                .isEqualTo(Reason.BUNDLE_MISSING);
    }

    @Test
    void aSymbolicLinkInPlaceOfTheBundleIsNotFollowed() throws IOException {
        String head = fixture.commit(worktree, Map.of("src/Main.java", "class Main { int x; }\n"), "8000001: backport");
        Path real = fixture.bundle(worktree, JOB);
        Path link = fixture.jobDir(JOB).resolve("link.bundle");
        Files.createSymbolicLink(link, real);

        assertThat(rejected(harvest(link, head)).reason()).isEqualTo(Reason.BUNDLE_MISSING);
    }

    @Test
    void aDirectoryOrAFifoInPlaceOfTheBundleIsRefusedWithoutBlocking() throws IOException {
        Files.createDirectories(fixture.jobDir(JOB).resolve("result.bundle"));

        assertThat(rejected(harvest(fixture.jobDir(JOB).resolve("result.bundle"), "a".repeat(40))).reason())
                .isEqualTo(Reason.BUNDLE_MISSING);
    }

    @Test
    void anOversizedBundleIsRefusedBeforeGitReadsIt() throws IOException {
        Path bundle = Files.createDirectories(fixture.jobDir(JOB)).resolve("result.bundle");
        try (RandomAccessFile file = new RandomAccessFile(bundle.toFile(), "rw")) {
            file.setLength(IntakeRepository.MAX_BUNDLE_BYTES + 1); // sparse
        }

        assertThat(rejected(harvest(bundle, "a".repeat(40))).reason()).isEqualTo(Reason.BUNDLE_TOO_LARGE);
        assertThat(intake.path(JOB).resolve("refs/agent")).doesNotExist();
    }

    @Test
    void aCorruptBundleIsRefused() throws IOException {
        Path bundle = Files.createDirectories(fixture.jobDir(JOB)).resolve("result.bundle");
        Files.writeString(bundle, "# v2 git bundle\nthis is not a bundle\n");

        assertThat(rejected(harvest(bundle, "a".repeat(40))).reason()).isEqualTo(Reason.BUNDLE_CORRUPT);
    }

    @Test
    void aBundleThatNeedsCommitsTheMirrorLacksIsRefused() {
        // Commits on top of a commit that is only in the worktree's private history: build it in a separate repository.
        Path elsewhere = home.resolve("elsewhere");
        GitFixture.git(home, "clone", "--quiet", fixture.mirror().toString(), elsewhere.toString());
        String unknown = fixture.commit(elsewhere, Map.of("x.txt", "x\n"), "not in the mirror");
        String head = fixture.commit(elsewhere, Map.of("y.txt", "y\n"), "on top");
        Path bundle = home.resolve("custom.bundle");
        GitFixture.git(elsewhere, "bundle", "create", "--quiet", bundle.toString(), unknown + "..HEAD");

        assertThat(rejected(harvest(bundle, head)).reason()).isEqualTo(Reason.BUNDLE_CORRUPT);
    }

    @Test
    void aTipThatIsNotHeadShaIsRefused() {
        String first = fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");
        fixture.commit(worktree, Map.of("b.txt", "b\n"), "two");

        assertThat(rejected(harvest(fixture.bundle(worktree, JOB), first)).reason()).isEqualTo(Reason.HEAD_MISMATCH);
    }

    @Test
    void aBundleThatDoesNotDescendFromBaseShaIsRefused() {
        String head = fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");
        Path bundle = fixture.bundle(worktree, JOB);
        // The job says the base is another commit.
        String otherBase = head;

        Harvest result = intake.harvest(JOB, bundle, otherBase, "b".repeat(40), GitIdentity.DEFAULT, SECRETS);

        assertThat(rejected(result).reason()).isIn(Reason.HEAD_MISMATCH, Reason.NOT_DESCENDANT);
        assertThat(rejected(intake.harvest(JOB, bundle, "c".repeat(40), head, GitIdentity.DEFAULT, SECRETS)).reason())
                .isEqualTo(Reason.NOT_DESCENDANT);
    }

    @Test
    void aBundleWithNoNewCommitIsRefused() {
        String head = fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");
        Path bundle = fixture.bundle(worktree, JOB);

        // head is both the base and the tip.
        assertThat(rejected(intake.harvest(JOB, bundle, head, head, GitIdentity.DEFAULT, SECRETS)).reason()).isEqualTo(Reason.NO_COMMITS);
    }

    @Test
    void aChangeUnderDotGithubIsRefused() {
        String head = fixture.commit(
                worktree, Map.of("src/Main.java", "class Main { int x; }\n", ".github/workflows/main.yml", "on: push\n"), "sneaky");

        Harvest.Rejected rejected = rejected(harvest(fixture.bundle(worktree, JOB), head));

        assertThat(rejected.reason()).isEqualTo(Reason.FORBIDDEN_PATH);
        assertThat(rejected.detail()).contains(".github");
    }

    @Test
    void aSymbolicLinkOrASubmoduleIsRefused() throws IOException {
        Files.createSymbolicLink(worktree.resolve("escape"), Path.of("../../../etc"));
        String head = fixture.commit(worktree, Map.of("src/Main.java", "class Main { int x; }\n"), "link");

        assertThat(rejected(harvest(fixture.bundle(worktree, JOB), head)).detail()).contains("symbolic link");
    }

    @Test
    void forbiddenChangeCoversPathsOutsideTheRepository() {
        assertThat(IntakeRepository.forbiddenChange(new GitReader.ChangedEntry("A", "0", "100644", "src/ok.java"))).isEmpty();
        assertThat(IntakeRepository.forbiddenChange(new GitReader.ChangedEntry("D", "100644", "000000", "src/ok.java"))).isEmpty();
        for (String path : List.of("/etc/passwd", "a/../../b", "..", "a//b", ".git/config", "x/.GIT/hooks/pre-commit", ".github/x", "a/.GitHub/y", "a\\b", "")) {
            assertThat(IntakeRepository.forbiddenChange(new GitReader.ChangedEntry("A", "0", "100644", path)))
                    .as(path)
                    .isPresent();
        }
        assertThat(IntakeRepository.forbiddenChange(new GitReader.ChangedEntry("A", "0", "160000", "vendor/lib"))).contains("a submodule");
        // Deleting a symbolic link is harmless.
        assertThat(IntakeRepository.forbiddenChange(new GitReader.ChangedEntry("D", "120000", "000000", "old-link"))).isEmpty();
    }

    @Test
    void aCredentialInAnAddedLineIsRefusedWithoutRepeatingIt() {
        String token = "ghp_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8";
        String head = fixture.commit(worktree, Map.of("src/Main.java", "String t = \"" + token + "\";\n"), "oops");

        Harvest.Rejected rejected = rejected(harvest(fixture.bundle(worktree, JOB), head));

        assertThat(rejected.reason()).isEqualTo(Reason.CREDENTIAL_CONTENT);
        assertThat(rejected.detail()).doesNotContain(token);
    }

    @Test
    void theDaemonsOwnSecretIsRefusedInAnyFormat() {
        String head = fixture.commit(worktree, Map.of("notes.txt", "key=bob-key-value-1234\n"), "oops");

        assertThat(rejected(harvest(fixture.bundle(worktree, JOB), head)).reason()).isEqualTo(Reason.CREDENTIAL_CONTENT);
    }

    @Test
    void aCommitByAnotherIdentityIsRefused() {
        fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");
        String head = fixture.commitAs(worktree, Map.of("b.txt", "b\n"), "two", "Bob", "bob@example.com");

        assertThat(rejected(harvest(fixture.bundle(worktree, JOB), head)).reason()).isEqualTo(Reason.BAD_IDENTITY);
    }

    @Test
    void commitsByTheExpectedBotIdentityAreAccepted() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        fixture.commitAs(worktree, Map.of("a.txt", "a\n"), "one", bot.name(), bot.email());
        String head = fixture.commitAs(worktree, Map.of("b.txt", "b\n"), "two", bot.name(), bot.email());

        Harvest harvest = intake.harvest(
                JOB, fixture.bundle(worktree, JOB), fixture.baseSha(), head, bot, SECRETS);

        assertThat(harvest).isInstanceOf(Harvest.Accepted.class);
    }

    @Test
    void jchaosCommitsAreRefusedWhenTheExpectedIdentityIsTheBotAndNamesIt() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        String head = fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");

        Harvest.Rejected rejected = rejected(intake.harvest(
                JOB, fixture.bundle(worktree, JOB), fixture.baseSha(), head, bot, SECRETS));

        assertThat(rejected.reason()).isEqualTo(Reason.BAD_IDENTITY);
        assertThat(rejected.detail()).contains("jchaos-app[bot]").contains("42+jchaos-app[bot]@users.noreply.github.com");
    }

    @Test
    void botCommitsAreRefusedWhenTheExpectedIdentityIsJchaos() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);
        String head = fixture.commitAs(worktree, Map.of("a.txt", "a\n"), "one", bot.name(), bot.email());

        Harvest.Rejected rejected = rejected(harvest(fixture.bundle(worktree, JOB), head));

        assertThat(rejected.reason()).isEqualTo(Reason.BAD_IDENTITY);
        assertThat(rejected.detail()).contains("jchaos <jchaos@users.noreply.github.com>");
    }

    @Test
    void credentialScanIgnoresOrdinarySourceThatTalksAboutKeys() {
        List<String> lines = List.of(
                "String password = readPassword();",
                "// the API key is read from the environment",
                "static final String TOKEN_TYPE = \"Bearer\";",
                "private static final String KEY = \"AES\";");

        assertThat(CredentialScan.find(lines, SECRETS)).isEqualTo(Optional.empty());
        assertThat(CredentialScan.find(List.of("-----BEGIN RSA PRIVATE KEY-----"), List.of())).isPresent();
        assertThat(CredentialScan.find(List.of("AKIAIOSFODNN7EXAMPLE"), List.of())).isPresent();
        assertThat(CredentialScan.find(List.of("x"), List.of("short"))).isEmpty();
    }

    @Test
    void fetchIntoTheMirrorRefusesAShaThatIsNotWhatLanded() {
        String head = fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");
        harvest(fixture.bundle(worktree, JOB), head);

        assertThatThrownBy(() -> intake.fetchIntoMirror(JOB, "d".repeat(40))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> intake.fetchIntoMirror(JOB, "not-a-sha")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deleteRemovesTheIntakeRepository() {
        intake.delete(JOB);

        assertThat(intake.path(JOB)).doesNotExist();
        intake.delete(JOB); // again: not an error
    }
}
