package jchaos.podman;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.git.Mount;
import jchaos.model.JobKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContainerSpecTest {

    private static ContainerSpec spec(JobKind kind, Optional<String> network, boolean secret) {
        return new ContainerSpec(
                "jchaos-J1", "jchaos-agent:1", "J1", "JDK-8212345", kind, List.of(), Map.of(), network, secret, 4, 9, 4096);
    }

    private static ContainerSpec spec(String name, String image, List<Mount> mounts, Map<String, String> env) {
        return new ContainerSpec(
                name, image, "J1", "JDK-8212345", JobKind.AUTHOR, mounts, env, Optional.empty(), false, 4, 9, 4096);
    }

    private static ContainerSpec withLimits(int cpus, int memoryGb, int pidsLimit) {
        return new ContainerSpec(
                "jchaos-J1", "jchaos-agent:1", "J1", "JDK-8212345", JobKind.AUTHOR, List.of(), Map.of(),
                Optional.empty(), false, cpus, memoryGb, pidsLimit);
    }

    @Test
    void agentKindsMayHaveANetworkAndTheSecret() {
        assertThat(spec(JobKind.AUTHOR, Optional.of("jchaos-internal"), true).passBobApiKey()).isTrue();
    }

    @Test
    void releaseContainerGetsNoSecretAndNoNetwork() {
        assertThat(spec(JobKind.RELEASE, Optional.empty(), false).network()).isEmpty();
        assertThatThrownBy(() -> spec(JobKind.RELEASE, Optional.empty(), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> spec(JobKind.RELEASE, Optional.of("jchaos-internal"), false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void egressCheckNeedsAllThree() {
        assertThat(new EgressCheck(true, true, true).ok()).isTrue();
        assertThat(new EgressCheck(false, true, true).ok()).isFalse();
        assertThat(new EgressCheck(true, false, true).ok()).isFalse();
        assertThat(new EgressCheck(true, true, false).ok()).isFalse();
    }

    // ---- names and images

    @ParameterizedTest
    @ValueSource(strings = {"", "-x", "a b", "a/b", "a;b", "a\nb", "a:b", "--rm"})
    void containerNamesAreRestricted(String name) {
        assertThatThrownBy(() -> spec(name, "jchaos-agent:1", List.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"jchaos-agent", "jchaos-agent:latest", "jchaos-agent:", "Jchaos:1", "-x:1", "a b:1", "a:1 --privileged"})
    void imagesNeedAnExplicitTagThatIsNeverLatest(String image) {
        assertThatThrownBy(() -> spec("jchaos-J1", image, List.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aPinnedImageTagIsAccepted() {
        assertThat(spec("jchaos-J1", "localhost/jchaos-agent:2026.1", List.of(), Map.of()).image())
                .isEqualTo("localhost/jchaos-agent:2026.1");
    }

    // ---- mounts

    @ParameterizedTest
    @ValueSource(strings = {"/a:b", "/a,b", "/a\n:b", "/a\n,b", "/a\tb", "relative/path"})
    void hostPathsOfMountsCannotInjectVolumeOptions(String host) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(new Mount(Path.of(host), "/workspace/jdk", false)), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"workspace", "/work:space", "/work,ro", "/work\n:ro", "/a\u0000b"})
    void containerPathsOfMountsCannotInjectVolumeOptions(String inside) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(new Mount(Path.of("/srv/w"), inside, false)), Map.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void anOrdinaryMountIsAccepted() {
        assertThat(spec("jchaos-J1", "jchaos-agent:1", List.of(new Mount(Path.of("/srv/w"), "/workspace/jdk", true)), Map.of()).mounts())
                .hasSize(1);
    }

    // ---- environment

    @ParameterizedTest
    @ValueSource(strings = {"", "1A", "A-B", "A B", "A=B", "A\nB", "A;B", "A$B"})
    void environmentNamesAreRestricted(String name) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(), Map.of(name, "x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a\nB=1", "a\rb", "a\u0000b", "a\u001bb"})
    void environmentValuesCannotCarryControlCharacters(String value) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(), Map.of("RELEASE_VERSION", value)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "BOB_API_KEY",
        "GITHUB_API_KEY",
        "GITHUB_APP_CLIENT_ID",
        "GITHUB_APP_INSTALLATION_ID",
        "GITHUB_APP_PRIVATE_KEY_FILE",
        "HOME"
    })
    void credentialsAndHomeAreNeverPlainEnvironmentValues(String name) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(), Map.of(name, "x")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("secret-value");
    }

    @ParameterizedTest
    @ValueSource(strings = {"GITHUB_APP_CLIENT_ID", "GITHUB_APP_INSTALLATION_ID", "GITHUB_APP_PRIVATE_KEY_FILE"})
    void gitHubAppVariablesAreReservedWhateverTheirValue(String name) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(), Map.of(name, "/home/u/.config/jchaos/github-app.pem")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(name + " is passed only as a secret");
    }

    @ParameterizedTest
    @ValueSource(strings = {"4", "0", "16", "007"})
    void jobsOfDigitsIsAccepted(String jobs) {
        assertThat(spec("jchaos-J1", "jchaos-agent:1", List.of(), Map.of("JOBS", jobs)).env()).containsEntry("JOBS", jobs);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " 4", "4 ", "4\n", "4\nX=1", "-1", "+1", "1.5", "4;rm -rf /", "$(id)", "`id`", "4 && id", "\u0664"})
    void jobsReachesReleaseShAsDigitsOnly(String jobs) {
        assertThatThrownBy(() -> spec("jchaos-J1", "jchaos-agent:1", List.of(), Map.of("JOBS", jobs)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- limits and labels

    @Test
    void limitsMustBePositive() {
        assertThat(withLimits(1, 1, 1).cpus()).isEqualTo(1);
        assertThatThrownBy(() -> withLimits(0, 9, 4096)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withLimits(4, 0, 4096)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> withLimits(4, 9, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void labelValuesCannotCarryControlCharacters() {
        assertThatThrownBy(() -> new ContainerSpec(
                        "jchaos-J1", "jchaos-agent:1", "J1\nx", "JDK-1", JobKind.AUTHOR, List.of(), Map.of(),
                        Optional.empty(), false, 4, 9, 4096))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ContainerSpec(
                        "jchaos-J1", "jchaos-agent:1", "J1", null, JobKind.AUTHOR, List.of(), Map.of(),
                        Optional.empty(), false, 4, 9, 4096))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void networkNamesAreRestricted() {
        assertThatThrownBy(() -> spec(JobKind.AUTHOR, Optional.of("--privileged"), true))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> spec(JobKind.AUTHOR, Optional.of("host net"), true))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void listsAreCopiedSoTheSpecCannotChangeAfterValidation() {
        java.util.ArrayList<Mount> mounts = new java.util.ArrayList<>();
        ContainerSpec spec = spec("jchaos-J1", "jchaos-agent:1", mounts, Map.of());
        mounts.add(new Mount(Path.of("/a:b"), "/x", false));
        assertThat(spec.mounts()).isEmpty();
    }
}
