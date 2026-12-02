package jchaos.cli;

import static org.assertj.core.api.Assertions.assertThat;

import io.quarkus.test.junit.main.Launch;
import io.quarkus.test.junit.main.LaunchResult;
import io.quarkus.test.junit.main.QuarkusMainLauncher;
import io.quarkus.test.junit.main.QuarkusMainTest;
import org.junit.jupiter.api.Test;

/** The {@code jchaosctl} subcommands through the real Picocli entry point, with the test profile's {@code jchaos.home}. */
@QuarkusMainTest
class JchaosctlTest {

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
                .contains("] credentials: ")
                .contains("] database integrity: ")
                .contains("] disk space: ")
                .contains("] egress proxy: ")
                .contains("] file permissions: ")
                .contains("] git version: ")
                .contains("] image: ")
                .contains("] master seed: ")
                .contains("] podman: ");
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
