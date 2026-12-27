/**
 * The startup recovery pass and reboot detection (architecture 3.4): {@link jchaos.recovery.RecoveryPass} runs steps 1
 * to 7, {@link jchaos.recovery.DatabaseRecovery} is the integrity check and the rebuild of {@code candidates}, and
 * {@code jchaos.recovery.reconcile} is the reconciliation with GitHub (step 6).
 */
package jchaos.recovery;
