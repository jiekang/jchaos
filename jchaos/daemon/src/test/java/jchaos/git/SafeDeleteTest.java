package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WP2.7: deleting what an agent wrote, without following symbolic links (architecture 9.1 rule 4). */
class SafeDeleteTest {

    @TempDir
    Path home;

    @Test
    void symbolicLinksAreRemovedAsLinksAndTheirTargetsSurvive() throws IOException {
        Path outside = Files.createDirectories(home.resolve("precious"));
        Path secret = Files.writeString(outside.resolve("state.db"), "keep me");
        Path tree = Files.createDirectories(home.resolve("worktrees/job"));
        Files.createSymbolicLink(tree.resolve("to-dir"), outside);
        Files.createSymbolicLink(tree.resolve("to-file"), secret);
        Files.createSymbolicLink(tree.resolve("dangling"), home.resolve("missing"));
        Files.writeString(tree.resolve("plain"), "x");

        SafeDelete.deleteTree(home, tree);

        assertThat(tree).doesNotExist();
        assertThat(secret).hasContent("keep me");
        assertThat(outside).isDirectory();
    }

    @Test
    void aTargetThatIsItselfASymbolicLinkIsRemovedAsALinkOnly() throws IOException {
        Path outside = Files.createDirectories(home.resolve("precious"));
        Files.writeString(outside.resolve("file"), "keep me");
        Path link = Files.createDirectories(home.resolve("worktrees")).resolve("job");
        Files.createSymbolicLink(link, outside);

        SafeDelete.deleteTree(home, link);

        assertThat(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(outside.resolve("file")).hasContent("keep me");
    }

    @Test
    void directoriesTheAgentMadeUnreadableAreStillDeleted() throws IOException {
        Path tree = Files.createDirectories(home.resolve("worktrees/job/locked/inner"));
        Files.writeString(tree.resolve("file"), "x");
        Files.setPosixFilePermissions(tree, PosixFilePermissions.fromString("---------"));
        Files.setPosixFilePermissions(tree.getParent(), PosixFilePermissions.fromString("r-x------"));

        SafeDelete.deleteTree(home, home.resolve("worktrees/job"));

        assertThat(home.resolve("worktrees/job")).doesNotExist();
    }

    @Test
    void aMissingTargetIsNotAnError() throws IOException {
        SafeDelete.deleteTree(home, home.resolve("worktrees/none"));
    }

    @Test
    void refusesHomeItselfAndAnythingOutsideIt() throws IOException {
        Path sibling = Files.createDirectories(home.resolveSibling(home.getFileName() + "-sibling"));
        try {
            assertThatThrownBy(() -> SafeDelete.deleteTree(home, home)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> SafeDelete.deleteTree(home, sibling)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> SafeDelete.deleteTree(home, home.resolve("worktrees/../..")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> SafeDelete.deleteTree(home, Path.of("/"))).isInstanceOf(IllegalArgumentException.class);
        } finally {
            Files.deleteIfExists(sibling);
        }
    }
}
