package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The hardened git factory. Golden tests of the argument vector and the environment. */
class GitCommandTest {

    private static final Path HOME = Path.of("/var/lib/jchaos");
    private static final String JOB = "01HZ0000000000000000000001";

    private static final List<String> HARDENING = List.of(
            "git",
            "--no-optional-locks",
            "-c", "core.hooksPath=/dev/null",
            "-c", "core.fsmonitor=false",
            "-c", "core.pager=cat",
            "-c", "credential.helper=",
            "-c", "gc.auto=0",
            "-c", "maintenance.auto=false",
            "-c", "protocol.allow=never");

    @Test
    void mirrorCommandHasTheExactHardenedArguments() {
        ProcessSpec spec = GitCommand.forMirror(HOME).spec("rev-parse", "HEAD");

        List<String> expected = new ArrayList<>(HARDENING);
        expected.add("--git-dir=/var/lib/jchaos/mirror.git");
        expected.addAll(List.of("rev-parse", "HEAD"));
        assertThat(spec.command()).isEqualTo(expected);
        assertThat(spec.workingDir()).contains(HOME);
        assertThat(spec.timeout()).isEqualTo(GitCommand.DEFAULT_TIMEOUT);
    }

    @Test
    void environmentHasNoConfigurationFilesPromptsOrPager() {
        ProcessSpec spec = GitCommand.forMirror(HOME).spec("status");

        assertThat(spec.env())
                .containsEntry("GIT_CONFIG_GLOBAL", "/dev/null")
                .containsEntry("GIT_CONFIG_NOSYSTEM", "1")
                .containsEntry("GIT_TERMINAL_PROMPT", "0")
                .containsEntry("GIT_PAGER", "cat")
                .containsEntry("PAGER", "cat")
                .containsEntry("GIT_OPTIONAL_LOCKS", "0")
                .doesNotContainKeys("GIT_DIR", "GIT_WORK_TREE", "GIT_AUTHOR_NAME", "GIT_CONFIG_COUNT");
        assertThat(spec.secretEnvNames()).isEmpty();
    }

    @Test
    void intakeCommandNamesTheIntakeRepository() {
        ProcessSpec spec = GitCommand.forIntake(HOME, JOB).spec("log");

        assertThat(spec.command()).contains("--git-dir=/var/lib/jchaos/intake/" + JOB + ".git");
    }

    @Test
    void everyProtocolIsDisabledUnlessAllowedForTheCommand() {
        assertThat(GitCommand.forMirror(HOME).spec("fetch").command())
                .contains("protocol.allow=never")
                .noneMatch(a -> a.endsWith(".allow=always"));

        List<String> https = GitCommand.forMirror(HOME).allowing(GitCommand.Protocol.HTTPS).spec("fetch").command();
        assertThat(https).contains("protocol.allow=never", "protocol.https.allow=always").doesNotContain("protocol.file.allow=always");

        List<String> file = GitCommand.forMirror(HOME).allowing(GitCommand.Protocol.FILE).spec("fetch").command();
        assertThat(file).contains("protocol.file.allow=always").doesNotContain("protocol.https.allow=always");
    }

    @Test
    void theTokenTravelsOnlyInTheEnvironmentAndIsASecret() {
        ProcessSpec spec = GitCommand.forMirror(HOME)
                .allowing(GitCommand.Protocol.HTTPS)
                .withOriginToken("ghp_0123456789abcdefghijklmnopqrstuvwxyz")
                .spec("fetch", "origin");

        assertThat(spec.command()).noneMatch(a -> a.contains("ghp_"));
        assertThat(spec.env())
                .containsEntry("GIT_CONFIG_COUNT", "1")
                .containsEntry("GIT_CONFIG_KEY_0", "http.https://github.com/.extraheader");
        assertThat(spec.secretEnvNames()).containsExactly("GIT_CONFIG_VALUE_0");
        assertThat(spec.env().get("GIT_CONFIG_VALUE_0")).startsWith("AUTHORIZATION: basic ");
        assertThat(spec.toString()).doesNotContain("AUTHORIZATION").doesNotContain("ghp_");
    }

    @Test
    void daemonIdentityIsSetThroughTheEnvironment() {
        ProcessSpec spec = GitCommand.forMirror(HOME).asDaemon(GitIdentity.DEFAULT).spec("commit-tree", "x");

        assertThat(spec.env())
                .containsEntry("GIT_AUTHOR_NAME", "jchaos")
                .containsEntry("GIT_AUTHOR_EMAIL", "jchaos@users.noreply.github.com")
                .containsEntry("GIT_COMMITTER_NAME", "jchaos")
                .containsEntry("GIT_COMMITTER_EMAIL", "jchaos@users.noreply.github.com");
    }

    @Test
    void identityPassedToAsDaemonIsSetThroughTheEnvironment() {
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);

        ProcessSpec spec = GitCommand.forMirror(HOME).asDaemon(bot).spec("commit-tree", "x");

        assertThat(spec.env())
                .containsEntry("GIT_AUTHOR_NAME", "jchaos-app[bot]")
                .containsEntry("GIT_AUTHOR_EMAIL", "42+jchaos-app[bot]@users.noreply.github.com")
                .containsEntry("GIT_COMMITTER_NAME", "jchaos-app[bot]")
                .containsEntry("GIT_COMMITTER_EMAIL", "42+jchaos-app[bot]@users.noreply.github.com");
    }

    @Test
    void extraSettingsAreAppendedAsDashC() {
        List<String> command = GitCommand.forMirror(HOME).withConfig("fetch.fsckObjects=true").spec("fetch").command();

        int index = command.indexOf("fetch.fsckObjects=true");
        assertThat(index).isPositive();
        assertThat(command.get(index - 1)).isEqualTo("-c");
    }

    @Test
    void commandWithoutARepositoryHasNoGitDirButStillRunsInHome() {
        ProcessSpec spec = GitCommand.withoutRepository(HOME).timeout(Duration.ofSeconds(10)).spec("version");

        assertThat(spec.command()).noneMatch(a -> a.startsWith("--git-dir"));
        assertThat(spec.workingDir()).contains(HOME);
        assertThat(spec.timeout()).isEqualTo(Duration.ofSeconds(10));
    }

    @Test
    void thereIsNoFactoryForAnUntrustedDirectoryAndAJobIdCannotNameAnotherPath() {
        assertThatThrownBy(() -> GitCommand.forIntake(HOME, "../../worktrees/" + JOB))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitCommand.forIntake(HOME, "")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitCommand.intakePath(HOME, "not-a-ulid")).isInstanceOf(IllegalArgumentException.class);
        // The only ways to get a GitCommand name the mirror, an intake repository, or no repository at all.
        assertThat(List.of(GitCommand.class.getDeclaredMethods()))
                .filteredOn(m -> Modifier.isPublic(m.getModifiers()) && Modifier.isStatic(m.getModifiers()))
                .extracting(Method::getName)
                .containsExactlyInAnyOrder(
                        "forMirror", "forIntake", "forFreshWorkspace", "withoutRepository", "intakePath", "mirrorPath", "requireArgument");
    }

    @Test
    void theFirstArgumentMustBeASubcommand() {
        assertThatThrownBy(() -> GitCommand.forMirror(HOME).spec("--upload-pack=evil", "fetch"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitCommand.forMirror(HOME).spec(List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void untrustedValuesThatLookLikeOptionsAreRefused() {
        assertThat(GitCommand.requireArgument("refs/heads/master")).isEqualTo("refs/heads/master");
        for (String bad : new String[] {"--upload-pack=x", "-x", "", "a\nb", "a\0b"}) {
            assertThatThrownBy(() -> GitCommand.requireArgument(bad)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> GitCommand.requireArgument(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aBlankTokenIsRefusedAndNoTokenMeansNoAuthorizationVariable() {
        assertThatThrownBy(() -> GitCommand.forMirror(HOME).withOriginToken(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThat(GitCommand.forMirror(HOME).spec("fetch").env()).doesNotContainKey("GIT_CONFIG_VALUE_0");
    }
}
