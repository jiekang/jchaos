package jchaos.podman;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.model.JobKind;
import org.junit.jupiter.api.Test;

class ContainerSpecTest {

    private static ContainerSpec spec(JobKind kind, Optional<String> network, boolean secret) {
        return new ContainerSpec(
                "jchaos-J1", "jchaos-agent:1", "J1", "JDK-8212345", kind, List.of(), Map.of(), network, secret, 4, 9, 4096);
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
}
