package jchaos.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import jchaos.fakes.TestConfig;
import jchaos.model.CandidateStatus;
import org.junit.jupiter.api.Test;

/** Boot-time configuration behaviour: environment overrides (10.1) and fail-fast validation. */
class ConfigBootTest {

    @Test
    void anEnvironmentVariableOverridesAFileValue() {
        JchaosConfig config = new SmallRyeConfigBuilder()
                .withMapping(JchaosConfig.class)
                .withConverter(Duration.class, 100, new DurationConverter())
                .withSources(
                        new PropertiesConfigSource(
                                Map.of("jchaos.home", "/var/jchaos", "jchaos.image.tag", "t", "jchaos.limits.max-containers", "5"),
                                "file",
                                250),
                        new EnvConfigSource(Map.of("JCHAOS_LIMITS_MAX_CONTAINERS", "7"), 300))
                .build()
                .getConfigMapping(JchaosConfig.class);

        assertThat(config.limits().maxContainers()).isEqualTo(7);
    }

    @Test
    void anInvalidConfigurationStopsTheBootAtStartup() {
        JchaosConfig invalid = TestConfig.of(Path.of("/var/jchaos"), Map.of("jchaos.limits.ccache-gb", "0"));

        assertThatThrownBy(() -> new ConfigBeans().validate(null, invalid))
                .isInstanceOf(JchaosConfigValidator.InvalidConfigException.class)
                .hasMessageContaining("jchaos.limits.ccache-gb");
    }

    @Test
    void aValidConfigurationPassesTheStartupCheck() {
        new ConfigBeans().validate(null, TestConfig.of(Path.of("/var/jchaos")));
    }

    @Test
    void theMergingStatusIsShownWithTheReviewingLabel() {
        assertThat(CandidateStatus.MERGING.label()).isEqualTo("status:reviewing");
    }
}
