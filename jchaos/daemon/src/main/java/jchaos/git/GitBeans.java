package jchaos.git;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import java.time.Clock;
import jchaos.config.JchaosConfig;

/** Application-wide beans of the git package: the one {@link ProcessRunner}, the one {@link MirrorLock} and the {@link IntakeRepository}. */
@ApplicationScoped
public class GitBeans {

    @Produces
    @Singleton
    @DefaultBean
    public ProcessRunner processRunner(Clock clock) {
        return new DefaultProcessRunner(clock);
    }

    @Produces
    @Singleton
    public MirrorLock mirrorLock() {
        return new MirrorLock();
    }

    @Produces
    @Singleton
    public IntakeRepository intakeRepository(ProcessRunner runner, JchaosConfig config, MirrorLock lock) {
        return new IntakeRepository(runner, config.home(), lock);
    }
}
