package jchaos.watch.triggers;

/**
 * Trigger T12: Gates G1 to G5 all hold (architecture 5.2, 8.3).
 */
public final class T12MergeTrigger {

    public record GateEvaluation(
            boolean g1ReviewApproved,
            boolean g2CleanApply,
            boolean g3CleanBuild,
            boolean g4Tier1Green,
            boolean g5Freshness) {

        public boolean allPass() {
            return g1ReviewApproved && g2CleanApply && g3CleanBuild && g4Tier1Green && g5Freshness;
        }
    }

    private T12MergeTrigger() {}

    public static boolean evaluate(GateEvaluation gates) {
        return gates != null && gates.allPass();
    }
}
