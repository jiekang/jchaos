package jchaos.store;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Disposes;
import jakarta.enterprise.inject.Produces;
import java.time.Clock;
import jchaos.config.JchaosConfig;

/**
 * The one {@link StateStore} of the daemon, {@code $JCHAOS_HOME/state.db}. It is created on first use, so the command
 * line tools that never inject it neither create nor migrate the database.
 */
@ApplicationScoped
public class StoreBeans {

    public static final String DATABASE_FILE = "state.db";

    @Produces
    @ApplicationScoped
    public StateStore stateStore(JchaosConfig config, Clock clock) {
        return SqliteStateStore.open(config.home().resolve(DATABASE_FILE), clock);
    }

    void close(@Disposes StateStore store) {
        store.close();
    }
}
