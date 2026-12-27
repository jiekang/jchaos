package jchaos.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.quarkus.test.junit.main.Launch;
import io.quarkus.test.junit.main.LaunchResult;
import io.quarkus.test.junit.main.QuarkusMainLauncher;
import io.quarkus.test.junit.main.QuarkusMainTest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** The {@code jchaosctl} subcommands through the real Picocli entry point, with the test profile's {@code jchaos.home}. */
@QuarkusMainTest
class JchaosctlTest {

    /** {@code jchaos.home} of the test profile (application.properties). */
    private static final Path COMMANDS = Path.of("target/jchaos-home/commands");

    private static void deleteCommands() throws IOException {
        if (Files.isDirectory(COMMANDS)) {
            try (Stream<Path> tree = Files.walk(COMMANDS)) {
                for (Path path : tree.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(path);
                }
            }
        }
    }

    @Test
    @Launch("--help")
    void helpListsTheWriteCommands(LaunchResult result) {
        assertThat(result.getOutput())
                .contains("pause")
                .contains("resume")
                .contains("scan-now")
                .contains("cancel")
                .contains("gc")
                .contains("release-verify")
                .contains("jobs");
    }

    @Test
    @Launch("jobs")
    void jobsListsTheSections(LaunchResult result) {
        assertThat(result.exitCode()).isZero();
        assertThat(result.getOutput()).containsAnyOf("running: ", "database: ");
    }

    @Test
    void cancelOfANonBugIdFailsWithUsageStatusAndWritesNothing(QuarkusMainLauncher launcher) throws IOException {
        deleteCommands();

        LaunchResult result = launcher.launch("cancel", "not-a-bug");

        assertThat(result.exitCode()).isEqualTo(2);
        assertThat(COMMANDS).doesNotExist();
    }

    @Test
    void gcQueuesACommandFile(QuarkusMainLauncher launcher) throws IOException {
        deleteCommands();
        try {
            LaunchResult result = launcher.launch("gc");

            assertThat(result.exitCode()).isZero();
            assertThat(result.getOutput()).contains("queued gc (");
            try (Stream<Path> files = Files.list(COMMANDS)) {
                assertThat(files.map(path -> path.getFileName().toString()).toList())
                        .hasSize(1)
                        .allMatch(name -> name.endsWith(".json"));
            }
        } finally {
            deleteCommands();
        }
    }

    @Test
    @Launch("status")
    void statusPrintsTheModeAndTheHeartbeat(LaunchResult result) {
        assertThat(result.exitCode()).isZero();
        assertThat(result.getOutput()).contains("mode: stage").contains("last heartbeat: ");
    }

    @Test
    void doctorListsEveryCheckAndNeverPrintsASecret(QuarkusMainLauncher launcher) {
        LaunchResult result = launcher.launch("doctor");

        assertThat(result.getOutput())
                .contains("mode: stage")
                .contains("] clock skew: ")
                .contains("] credentials: ")
                .contains("] database integrity: ")
                .contains("] disk space: ")
                .contains("] egress proxy: ")
                .contains("] file permissions: ")
                .contains("] git version: ")
                .contains("] image: ")
                .contains("] master seed: ")
                .contains("] podman: ")
                .contains("] token scopes: ");
        String github = System.getenv("GITHUB_API_KEY");
        String bob = System.getenv("BOB_API_KEY");
        if (github != null && github.length() >= 4) {
            assertThat(result.getOutput()).doesNotContain(github);
        }
        if (bob != null && bob.length() >= 4) {
            assertThat(result.getOutput()).doesNotContain(bob);
        }
    }
}
