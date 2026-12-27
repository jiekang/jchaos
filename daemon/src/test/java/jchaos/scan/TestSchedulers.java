package jchaos.scan;

import java.time.Clock;
import jchaos.config.JchaosConfig;
import jchaos.git.MirrorManager;
import jchaos.store.StateStore;

/**
 * Builds a real {@link DailyScheduler} outside CDI for tests in other packages: its collaborators are package-private
 * injection points, so the wiring has to live in this package.
 */
public final class TestSchedulers {

    private TestSchedulers() {}

    public static DailyScheduler create(JchaosConfig config, StateStore store, MirrorManager mirror, Clock clock) {
        DailyScheduler scheduler = new DailyScheduler();
        scheduler.config = config;
        scheduler.store = store;
        scheduler.mirrorManager = mirror;
        scheduler.clock = clock;
        return scheduler;
    }
}
