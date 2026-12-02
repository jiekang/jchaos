package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import jchaos.fakes.FakeExecutables;
import jchaos.fakes.TestConfig;
import jchaos.ops.DoctorCheck;
import jchaos.ops.GitVersionCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** WP2.7: the {@code git} 2.45.1 floor of architecture 9.1 rule 3. */
class GitVersionTest {

    @TempDir
    Path dir;

    @Test
    void parsesTheOutputOfGitVersion() {
        assertThat(GitVersion.parse("git version 2.56.1\n")).contains(new GitVersion(2, 56, 1));
        assertThat(GitVersion.parse("git version 2.45\n")).contains(new GitVersion(2, 45, 0));
        assertThat(GitVersion.parse("git version 2.39.5 (Apple Git-154)")).contains(new GitVersion(2, 39, 5));
        assertThat(GitVersion.parse("git version 2.45.1.windows.1")).contains(new GitVersion(2, 45, 1));
        assertThat(GitVersion.parse("not git")).isEmpty();
        assertThat(GitVersion.parse("")).isEmpty();
    }

    @Test
    void comparesOnMajorMinorPatch() {
        GitVersion floor = GitCommand.MINIMUM_VERSION;

        assertThat(floor).isEqualTo(new GitVersion(2, 45, 1));
        assertThat(new GitVersion(2, 45, 1).atLeast(floor)).isTrue();
        assertThat(new GitVersion(2, 45, 0).atLeast(floor)).isFalse();
        assertThat(new GitVersion(2, 44, 9).atLeast(floor)).isFalse();
        assertThat(new GitVersion(2, 46, 0).atLeast(floor)).isTrue();
        assertThat(new GitVersion(3, 0, 0).atLeast(floor)).isTrue();
        assertThat(new GitVersion(1, 99, 99).atLeast(floor)).isFalse();
    }

    @Test
    void checkPassesOnANewEnoughGit() {
        assertThat(check("a", "git version 2.45.1\n", 0).run()).isEqualTo(DoctorCheck.Result.pass("git 2.45.1"));
    }

    @Test
    void checkFailsOnAGitThatIsTooOld() {
        assertThat(check("b", "git version 2.43.0\n", 0).run())
                .isEqualTo(DoctorCheck.Result.fail("git 2.43.0 is older than 2.45.1"));
    }

    @Test
    void checkFailsOnAnUnreadableVersionOrAFailingGit() {
        assertThat(check("c", "something else\n", 0).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(check("d", "git version 2.56.1\n", 1).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void checkFailsWhenGitIsNotInstalled() throws Exception {
        Path empty = Files.createDirectories(dir.resolve("empty"));
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(spec.withEnv("PATH", empty.toString()));

        DoctorCheck.Result result = new GitVersionCheck(runner, TestConfig.of(dir)).run();

        assertThat(result).isEqualTo(DoctorCheck.Result.fail("git cannot be run"));
    }

    @Test
    void checkRunsGitThroughTheHardenedFactoryFromHome() throws Exception {
        FakeExecutables fakes = FakeExecutables.in(dir).respond("git", 0, "git version 2.56.1\n", "");
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(spec));

        new GitVersionCheck(runner, TestConfig.of(dir)).run();

        FakeExecutables.Call call = fakes.calls("git").get(0);
        assertThat(call.args()).contains("--no-optional-locks", "protocol.allow=never").endsWith("version");
        assertThat(call.workingDir()).isEqualTo(dir.toRealPath());
        assertThat(GitCommand.withoutRepository(dir).timeout(Duration.ofSeconds(10)).spec("version").timeout())
                .isEqualTo(Duration.ofSeconds(10));
    }

    private GitVersionCheck check(String name, String stdout, int exit) {
        FakeExecutables fakes = FakeExecutables.in(dir.resolve(name)).respond("git", exit, stdout, "");
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(spec));
        return new GitVersionCheck(runner, TestConfig.of(dir));
    }
}
