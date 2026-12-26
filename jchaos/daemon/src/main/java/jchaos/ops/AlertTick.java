package jchaos.ops;

import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Objects;
import jchaos.github.OpContext;
import org.jboss.logging.Logger;

/**
 * Evaluates the alert rules every 5 minutes (architecture 12). A constant, not a setting. A tick of its own, so that a
 * stuck publication cannot silence the alerts. The scheduler is halted until {@code DaemonLifecycle} has started the
 * daemon, so no rule runs before the recovery pass.
 */
@ApplicationScoped
public class AlertTick {

    private static final Logger LOG = Logger.getLogger(AlertTick.class);

    private final AlertEngine engine;

    @Inject
    public AlertTick(AlertEngine engine) {
        this.engine = Objects.requireNonNull(engine, "engine");
    }

    @Scheduled(every = "5m", concurrentExecution = ConcurrentExecution.SKIP)
    void scheduledTick() {
        tick();
    }

    /** One evaluation of every rule. A failure (for example an unreachable GitHub) is logged, and the next tick retries. */
    public void tick() {
        try {
            LOG.debugf("alerts: evaluating the alert rules");
            engine.evaluateAll(OpContext.none());
            LOG.debugf("alerts: evaluation finished");
        } catch (RuntimeException e) {
            LOG.warnf(e, "alert evaluation failed (%s), the next tick retries", e.getClass().getSimpleName());
        }
    }
}
