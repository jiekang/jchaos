package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.fakes.GitFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The read-only queries, against a real repository. */
class GitReaderTest {

    @TempDir
    Path home;

    private GitFixture fixture;
    private GitReader mirror;
    private Path worktree;

    @BeforeEach
    void setUp() {
        GitFixture.assumeGit();
        fixture = GitFixture.create(home);
        mirror = new GitReader(new DefaultProcessRunner(Clock.systemUTC()), GitCommand.forMirror(home));
        worktree = fixture.addWorktree(GitFixture.JOB);
    }

    @Test
    void resolveReturnsTheCommitOrEmpty() {
        assertThat(mirror.resolve("master")).contains(fixture.baseSha());
        assertThat(mirror.resolve(fixture.baseSha().substring(0, 12))).contains(fixture.baseSha());
        assertThat(mirror.resolve("no-such-ref")).isEmpty();
        assertThatThrownBy(() -> mirror.resolve("--all")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void existsAndAncestry() {
        String head = fixture.commit(worktree, Map.of("src/A.java", "class A {}\n"), "1234567: add A");

        // The commit lives in the object store that the worktree shares with the mirror.
        assertThat(mirror.exists(head)).isTrue();
        assertThat(mirror.exists("0".repeat(40))).isFalse();
        assertThat(mirror.isAncestor(fixture.baseSha(), head)).isTrue();
        assertThat(mirror.isAncestor(head, fixture.baseSha())).isFalse();
        assertThat(mirror.isAncestor(head, head)).isTrue();
        assertThat(mirror.parents(head)).containsExactly(fixture.baseSha());
        assertThat(mirror.parents(fixture.baseSha())).isEmpty();
        assertThat(mirror.subject(head)).contains("1234567: add A");
        assertThat(mirror.subject("0".repeat(40))).isEmpty();
    }

    @Test
    void changedPathsAndEntriesIncludeModesAndStatus() throws Exception {
        Files.createSymbolicLink(worktree.resolve("link"), Path.of("/etc/passwd"));
        String head = fixture.commit(
                worktree,
                new LinkedHashMap<>(Map.of("src/Main.java", "class Main { int x; }\n", "docs/new file.txt", "x\n")),
                "change");

        assertThat(mirror.changedPaths(fixture.baseSha(), head))
                .containsExactlyInAnyOrder("src/Main.java", "docs/new file.txt", "link");
        assertThat(mirror.changedPaths(head)).containsExactlyInAnyOrder("src/Main.java", "docs/new file.txt", "link");
        assertThat(mirror.changedPaths(fixture.baseSha()))
                .containsExactlyInAnyOrder("src/Main.java", "make/autoconf/version-numbers", "README.md");
        assertThat(mirror.changedEntries(fixture.baseSha(), head))
                .contains(
                        new GitReader.ChangedEntry("M", "100644", "100644", "src/Main.java"),
                        new GitReader.ChangedEntry("A", "000000", "100644", "docs/new file.txt"),
                        new GitReader.ChangedEntry("A", "000000", "120000", "link"));
    }

    @Test
    void addedLinesAreExactlyThePlusLinesOfTheHunks() {
        String head = fixture.commit(
                worktree,
                Map.of("src/Main.java", "class Main {}\n++ not a header\n+++ also content\n", "docs/new.txt", "one\ntwo\n"),
                "change");

        assertThat(mirror.addedLines(fixture.baseSha(), head))
                .containsExactlyInAnyOrder("++ not a header", "+++ also content", "one", "two");
    }

    @Test
    void identitiesListAuthorAndCommitterOfEachCommit() {
        fixture.commit(worktree, Map.of("a.txt", "a\n"), "one");
        String head = fixture.commitAs(worktree, Map.of("b.txt", "b\n"), "two", "Someone", "someone@example.com");

        List<GitReader.CommitIdentity> identities = mirror.identities(fixture.baseSha(), head);

        assertThat(identities).hasSize(2);
        assertThat(identities).filteredOn(i -> i.isBy(GitIdentity.DEFAULT)).hasSize(1);
        assertThat(identities)
                .filteredOn(i -> !i.isBy(GitIdentity.DEFAULT))
                .singleElement()
                .satisfies(i -> assertThat(i.authorEmail()).isEqualTo("someone@example.com"));
    }

    @Test
    void emptyCommitHasTheTreeOfItsParent() {
        String empty = fixture.commit(worktree, Map.of(), "Retrigger CI");
        String real = fixture.commit(worktree, Map.of("a.txt", "a\n"), "real");

        assertThat(mirror.isEmptyCommit(empty)).isTrue();
        assertThat(mirror.isEmptyCommit(real)).isFalse();
        assertThat(mirror.isEmptyCommit(fixture.baseSha())).isFalse();
    }

    @Test
    void showFileReadsABlobWithoutACheckout() {
        assertThat(mirror.showFile("master", "make/autoconf/version-numbers")).contains("DEFAULT_VERSION_UPDATE=33\n");
        assertThat(mirror.showFile("master", "no/such/file")).isEmpty();
        assertThat(mirror.showFile("no-such-ref", "README.md")).isEmpty();
    }

    @Test
    void commitsAreListedOldestFirstFromTheFirstParentChain() {
        String one = fixture.commit(worktree, Map.of("a.txt", "a\n"), "8000001: first");
        String two = fixture.commit(worktree, Map.of("b.txt", "b\n"), "8000002: second");
        fixture.setMaster(two);

        List<UpstreamCommit> commits = mirror.commitsBetween(Optional.of(fixture.baseSha()), "master");

        assertThat(commits).extracting(UpstreamCommit::sha).containsExactly(one, two);
        assertThat(commits.get(1).subject()).isEqualTo("8000002: second");
        assertThat(mirror.commitsBetween(Optional.empty(), "master")).hasSize(3);
        assertThat(mirror.commitsBetween(Optional.of(two), "master")).isEmpty();
    }

    @Test
    void commitsSinceFiltersOnTheCommitterDate() {
        String head = fixture.commit(worktree, Map.of("a.txt", "a\n"), "8000001: first");
        fixture.setMaster(head);

        assertThat(mirror.commitsSince(Instant.now().minusSeconds(3600), "master")).hasSize(2);
        assertThat(mirror.commitsSince(Instant.now().plusSeconds(3600), "master")).isEmpty();
    }

    @Test
    void bugLookupMatchesTheSubjectPrefixOnly() {
        fixture.commit(worktree, Map.of("a.txt", "a\n"), "8000001: first\n\nBackport of 8000002: not a subject");
        String second = fixture.commit(worktree, Map.of("b.txt", "b\n"), "8000002: second");
        fixture.setMaster(second);

        assertThat(mirror.findByBug("8000002", "master")).map(UpstreamCommit::sha).contains(second);
        assertThat(mirror.hasBug("8000001", "master")).isTrue();
        assertThat(mirror.hasBug("800000", "master")).isFalse();
        assertThat(mirror.hasBug("9999999", "master")).isFalse();
        assertThatThrownBy(() -> mirror.hasBug("8000001 --all", "master")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aTruncatedAnswerIsAnErrorNotAShortAnswer() {
        GitReader tiny =
                new GitReader(new DefaultProcessRunner(Clock.systemUTC()), GitCommand.forMirror(home).maxOutputBytes(10));
        String head = fixture.commit(worktree, Map.of("src/Main.java", "x".repeat(200) + "\n"), "big");

        assertThatThrownBy(() -> tiny.changedEntries(fixture.baseSha(), head))
                .isInstanceOf(ProcessException.class)
                .hasMessageContaining("capture limit");
    }
}
