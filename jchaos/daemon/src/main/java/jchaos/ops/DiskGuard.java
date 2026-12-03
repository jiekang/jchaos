package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jchaos.git.MirrorManager;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;

/**
 * The disk guard action behind {@code jchaosctl gc} (architecture 14.4, 9). Work package 6.3 owns the guard itself
 * (pruning old workspaces and job directories, {@code git gc} of the mirror). Until then {@link #collect} records the
 * free space in a {@code disk_guard} event and prunes nothing.
 */
@ApplicationScoped
public class DiskGuard {

    private static final long BYTES_PER_GB = 1L << 30;

    private final StateStore store;
    private final MirrorManager mirror;

    @Inject
    public DiskGuard(StateStore store, MirrorManager mirror) {
        this.store = store;
        this.mirror = mirror;
    }

    /** Runs the collection now. */
    public void collect() {
        store.appendEvent(NewEvent.of(EventTypes.DISK_GUARD)
                .with("free_gb", mirror.freeBytes() / BYTES_PER_GB)
                .with("source", "command"));
    }
}
