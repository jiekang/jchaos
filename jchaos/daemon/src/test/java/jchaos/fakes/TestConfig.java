package jchaos.fakes;

import io.quarkus.runtime.configuration.DurationConverter;
import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfigBuilder;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import jchaos.config.JchaosConfig;

/** A {@link JchaosConfig} for unit tests: the defaults of architecture 10.1 plus the two required keys. */
public final class TestConfig {

    private TestConfig() {}

    public static JchaosConfig of(Path home) {
        return of(home, Map.of());
    }

    public static JchaosConfig of(Path home, Map<String, String> overrides) {
        Map<String, String> props = new HashMap<>();
        props.put("jchaos.home", home.toString());
        props.put("jchaos.image.tag", "test");
        props.putAll(overrides);
        return new SmallRyeConfigBuilder()
                .withMapping(JchaosConfig.class)
                .withConverter(Duration.class, 100, new DurationConverter())
                .withSources(new PropertiesConfigSource(props, "test", 500))
                .build()
                .getConfigMapping(JchaosConfig.class);
    }
}
