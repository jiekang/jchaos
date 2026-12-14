package jchaos.scan;

import io.quarkus.scheduler.Scheduled;
import io.quarkus.scheduler.Scheduled.ConcurrentExecution;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Objects;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import org.jboss.logging.Logger;

/**
 * Retries a failed daily scan every 5 minutes until a scan completes successfully.
 */
@ApplicationScoped
public class ScanRetryScheduler {

    private static final Logger LOG = Logger.getLogger(ScanRetryScheduler.class);

    private final DailyScheduler scheduler;
    private final StateStore store;

    @Inject
    public ScanRetryScheduler(DailyScheduler scheduler, StateStore store) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.store = Objects.requireNonNull(store, "store");
    }

    @Scheduled(every = "5m", identity = "jchaos-scan-retry", concurrentExecution = ConcurrentExecution.SKIP)
    void scheduledRetry() {
        retryIfNeeded();
    }

    /**
     * Retries the daily scan if the failure marker is present.
     */
    public void retryIfNeeded() {
        if (store.syncState(SyncKeys.SCAN_FAILED_SINCE).isPresent()) {
            LOG.info("Retrying failed daily scan...");
            scheduler.scanNow();
        }
    }
}
