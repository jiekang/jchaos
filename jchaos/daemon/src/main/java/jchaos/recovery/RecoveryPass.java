package jchaos.recovery;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import jchaos.config.JchaosConfig;
import jchaos.config.Mode;
import jchaos.git.MirrorManager;
import jchaos.git.RepairReport;
import jchaos.github.GitHubGateway;
import jchaos.pr.Janitor;
import jchaos.recovery.reconcile.GitHubReconciler;
import jchaos.recovery.reconcile.ReconcileReport;
import jchaos.store.Durability;
import jchaos.store.EventTypes;
import jchaos.store.NewEvent;
import jchaos.store.StateStore;
import jchaos.store.SyncKeys;
import jchaos.supervisor.ContainerSupervisor;
import org.jboss.logging.Logger;

/**
 * The startup recovery pass (architecture 3.4.3), run by {@code DaemonLifecycle} after the boot id was recorded and
 * before the scheduler resumes. Every step is idempotent: a crash during the pass is handled by running it again.
 *
 * <ol>
 *   <li>Repair the mirror ({@link MirrorManager#repair}) and fetch the intake refs of unprocessed results again from
 *       their bundles ({@link ContainerSupervisor#restoreIntakeRefs}).</li>
 *   <li>The database integrity check: {@link DatabaseRecovery#moveAsideIfUnusable} ran before the store was opened,
 *       and here the candidates are rebuilt from GitHub if it moved the database aside.</li>
 *   <li>and 4. Harvest results, reattach to running containers, mark the others {@code LOST}
 *       ({@link ContainerSupervisor#recover}).</li>
 *   <li>Reset the workspaces: the containers, worktrees and intake refs of no needed job are removed
 *       ({@link ContainerSupervisor#sweepOrphans}).</li>
 *   <li>Reconcile with GitHub ({@link GitHubReconciler}; stage mode skips the rows that push, open a PR, review, merge
 *       or tag).</li>
 *   <li>Create the missing labels and the control issue, run the janitor once (production mode only), and make the
 *       first watch cycle ignore the stored watermark and ETags. The caller resumes the scheduler.</li>
 * </ol>
 *
 * <p>A step that throws is recorded as {@code failed} and the pass goes on: the next start runs it again, and the
 * daemon's loops are idempotent over the same state. The exception is logged by its class only.
 */
@ApplicationScoped
public class RecoveryPass {

    private static final Logger LOG = Logger.getLogger(RecoveryPass.class);

    private final StateStore store;
    private final MirrorManager mirror;
    private final ContainerSupervisor supervisor;
    private final GitHubGateway gateway;
    private final Janitor janitor;
    private final GitHubReconciler reconciler;
    private final JchaosConfig config;

    @Inject
    public RecoveryPass(
            StateStore store,
            MirrorManager mirror,
            ContainerSupervisor supervisor,
            GitHubGateway gateway,
            Janitor janitor,
            GitHubReconciler reconciler,
            JchaosConfig config) {
        this.store = store;
        this.mirror = mirror;
        this.supervisor = supervisor;
        this.gateway = gateway;
        this.janitor = janitor;
        this.reconciler = reconciler;
        this.config = config;
    }

    /**
     * Runs the pass and records the {@code recovery_pass} event.
     *
     * @param rebooted  whether the kernel boot id changed since the last start
     * @param bootstrap creates the missing labels and the control issue (step 7); an unreachable GitHub must not throw
     */
    public synchronized RecoveryReport run(boolean rebooted, Runnable bootstrap) {
        Map<String, String> steps = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        LOG.debugf("recovery: pass started (machine rebooted: %s, %s mode)", rebooted, config.mode().wire());

        step(steps, RecoveryReport.REPAIR_GIT, () -> {
            RepairReport repaired = mirror.repair();
            int restored = supervisor.restoreIntakeRefs();
            counts.put("intake_refs_restored", restored);
            return repaired.staleLocksRemoved() > 0 || repaired.recloned() || restored > 0;
        });

        step(steps, RecoveryReport.CHECK_SQLITE, () -> {
            if (!DatabaseRecovery.rebuildPending(config.home())) {
                return false;
            }
            counts.put("candidates_rebuilt", DatabaseRecovery.rebuildCandidates(config.home(), store, gateway));
            return true;
        });

        ContainerSupervisor.Recovered[] recovered = new ContainerSupervisor.Recovered[1];
        step(steps, RecoveryReport.HARVEST_RESULTS, () -> {
            recovered[0] = supervisor.recover(rebooted);
            counts.put("reattached", recovered[0].reattached());
            return recovered[0].harvested() > 0;
        });
        steps.put(
                RecoveryReport.REATTACH_OR_REQUEUE,
                recovered[0] == null
                        ? RecoveryReport.FAILED
                        : recovered[0].lost() + recovered[0].requeued() > 0 ? RecoveryReport.REPAIRED : RecoveryReport.OK);

        step(steps, RecoveryReport.RESET_WORKSPACES, () -> supervisor.sweepOrphans() > 0);

        ReconcileReport[] reconciled = new ReconcileReport[1];
        step(steps, RecoveryReport.RECONCILE_GITHUB, () -> {
            reconciled[0] = reconciler.reconcile();
            return reconciled[0].total() > 0;
        });
        if (reconciled[0] != null) {
            counts.put("reconcile_actions", reconciled[0].total());
            counts.put("reconcile_failures", reconciled[0].failures());
            if (reconciled[0].failures() > 0) {
                steps.put(RecoveryReport.RECONCILE_GITHUB, RecoveryReport.FAILED);
            }
        }

        step(steps, RecoveryReport.RELEASE_DISPATCHER, () -> {
            bootstrap.run();
            if (config.mode() == Mode.PRODUCTION) {
                janitor.runJanitorPass();
            }
            return resetWatcher();
        });

        RecoveryReport report = new RecoveryReport(steps);
        store.run(Durability.NORMAL, writer -> writer.appendEvent(NewEvent.of(EventTypes.RECOVERY_PASS)
                .with("steps", report.steps())
                .with("rebooted", rebooted)
                .with("counts", counts)));
        LOG.infof("recovery pass finished: %s", report.steps());
        return report;
    }

    /** The first watch cycle after a start ignores the stored watermark and ETags, so it sees every issue and PR. */
    private boolean resetWatcher() {
        boolean[] removed = {false};
        store.run(Durability.NORMAL, writer -> {
            for (String key : new String[] {SyncKeys.ISSUES_WATERMARK, SyncKeys.ISSUES_ETAG, SyncKeys.PRS_ETAG}) {
                removed[0] |= writer.removeSyncState(key);
            }
        });
        return removed[0];
    }

    private static void step(Map<String, String> steps, String name, BooleanSupplier work) {
        LOG.debugf("recovery: step %s started", name);
        try {
            steps.put(name, work.getAsBoolean() ? RecoveryReport.REPAIRED : RecoveryReport.OK);
            LOG.debugf("recovery: step %s finished: %s", name, steps.get(name));
        } catch (RuntimeException e) {
            LOG.warnf("recovery step %s failed: %s", name, e.getClass().getSimpleName());
            steps.put(name, RecoveryReport.FAILED);
        }
    }
}
