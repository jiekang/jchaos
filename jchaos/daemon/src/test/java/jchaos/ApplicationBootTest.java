package jchaos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.quarkus.scheduler.Scheduler;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Clock;
import jchaos.config.JchaosConfig;
import jchaos.config.JchaosConfigValidator;
import jchaos.config.Mode;
import jchaos.dispatch.Dispatcher;
import jchaos.supervisor.ContainerSupervisor;
import org.junit.jupiter.api.Test;

/** The packaged application boots with its fixed settings and the defaults of architecture 10.1. */
@QuarkusTest
class ApplicationBootTest {

    @Inject
    JchaosConfig config;

    @Inject
    Clock clock;

    @Inject
    Scheduler scheduler;

    @Inject
    ContainerSupervisor supervisor;

    @Inject
    Dispatcher dispatcher;

    @Test
    void bootsInStageModeWithAValidConfiguration() {
        assertThat(config.mode()).isEqualTo(Mode.STAGE);
        assertThat(JchaosConfigValidator.validate(config)).isEmpty();
    }

    @Test
    void thereIsNoListener() {
        // The daemon opens no port (architecture 3.1, 11). Without an HTTP server extension there is nothing to bind.
        assertThatThrownBy(() -> Class.forName("io.quarkus.vertx.http.runtime.HttpConfiguration"))
                .isInstanceOf(ClassNotFoundException.class);
    }

    @Test
    void theSchedulerStartsHalted() {
        assertThat(scheduler.isRunning()).isFalse();
    }

    @Test
    void theClockIsInjectable() {
        assertThat(clock.instant()).isNotNull();
    }

    @Test
    void theContainerSupervisorIsWired() {
        // Injecting it makes the container build check every dependency: store, mirror, Podman client, intake, secrets.
        assertThat(supervisor).isNotNull();
    }

    @Test
    void theDispatcherIsWired() {
        // Injecting it checks the command consumer, the daily scheduler, the disk guard and the launch planner too.
        assertThat(dispatcher).isNotNull();
    }
}
