package jchaos.config;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Produces;
import java.time.Clock;

/** Application-wide beans of the config package: the {@link Clock} (never call {@code Instant.now()} directly) and the fail-fast validation. */
@ApplicationScoped
public class ConfigBeans {

    /** The one clock of the daemon. Tests replace it with a fixed or adjustable clock. */
    @Produces
    @ApplicationScoped
    public Clock clock() {
        return Clock.systemUTC();
    }

    /** Fails the boot on an invalid configuration (architecture 10.1). */
    void validate(@Observes StartupEvent event, JchaosConfig config) {
        JchaosConfigValidator.requireValid(config);
    }
}
