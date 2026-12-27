package jchaos.watch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import jchaos.config.Mode;
import jchaos.model.CandidateStatus;
import org.junit.jupiter.api.Test;

class StateMachineTest {

    @Test
    void testDiscoveredTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.DISCOVERED, CandidateStatus.EXCLUDED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.DISCOVERED, CandidateStatus.QUEUED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.DISCOVERED, CandidateStatus.STAGED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.DISCOVERED, CandidateStatus.BLOCKED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.DISCOVERED, CandidateStatus.FAILED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.DISCOVERED, CandidateStatus.PR_OPEN)).isFalse();
    }

    @Test
    void testStagedTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.STAGED, CandidateStatus.QUEUED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.STAGED, CandidateStatus.BLOCKED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.STAGED, CandidateStatus.FAILED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.STAGED, CandidateStatus.AUTHORING)).isFalse();
    }

    @Test
    void testBlockedTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.BLOCKED, CandidateStatus.QUEUED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.BLOCKED, CandidateStatus.FAILED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.BLOCKED, CandidateStatus.PR_OPEN)).isFalse();
    }

    @Test
    void testQueuedTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.QUEUED, CandidateStatus.AUTHORING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.QUEUED, CandidateStatus.FAILED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.QUEUED, CandidateStatus.MERGED)).isFalse();
    }

    @Test
    void testAuthoringTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.AUTHORING, CandidateStatus.PR_OPEN)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.AUTHORING, CandidateStatus.BLOCKED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.AUTHORING, CandidateStatus.FAILED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.AUTHORING, CandidateStatus.REVIEWING)).isFalse();
    }

    @Test
    void testPrOpenTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.PR_OPEN, CandidateStatus.REVIEWING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.PR_OPEN, CandidateStatus.FIXING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.PR_OPEN, CandidateStatus.CLOSED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.PR_OPEN, CandidateStatus.FAILED)).isTrue();
    }

    @Test
    void testReviewingTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.REVIEWING, CandidateStatus.FIXING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.REVIEWING, CandidateStatus.MERGING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.REVIEWING, CandidateStatus.CLOSED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.REVIEWING, CandidateStatus.FAILED)).isTrue();
    }

    @Test
    void testFixingTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.FIXING, CandidateStatus.PR_OPEN)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.FIXING, CandidateStatus.REVIEWING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.FIXING, CandidateStatus.BLOCKED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.FIXING, CandidateStatus.CLOSED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.FIXING, CandidateStatus.FAILED)).isTrue();
    }

    @Test
    void testMergingTransitions() {
        assertThat(StateMachine.isValidTransition(CandidateStatus.MERGING, CandidateStatus.MERGED)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.MERGING, CandidateStatus.REVIEWING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.MERGING, CandidateStatus.FIXING)).isTrue();
        assertThat(StateMachine.isValidTransition(CandidateStatus.MERGING, CandidateStatus.FAILED)).isTrue();
    }

    @Test
    void testTerminalStatesHaveNoOutgoingTransitions() {
        for (CandidateStatus terminal : CandidateStatus.values()) {
            if (terminal.isTerminal()) {
                for (CandidateStatus target : CandidateStatus.values()) {
                    if (target != terminal) {
                        assertThat(StateMachine.isValidTransition(terminal, target))
                                .as("Transition from terminal " + terminal + " to " + target)
                                .isFalse();
                    }
                }
            }
        }
    }

    @Test
    void validateTransitionThrowsOnInvalid() {
        assertThatThrownBy(() -> StateMachine.validateTransition(CandidateStatus.MERGED, CandidateStatus.QUEUED))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void helperMethodsResolveCorrectly() {
        assertThat(StateMachine.onTriageAccepted(Mode.STAGE, false)).isEqualTo(CandidateStatus.STAGED);
        assertThat(StateMachine.onTriageAccepted(Mode.STAGE, true)).isEqualTo(CandidateStatus.STAGED);
        assertThat(StateMachine.onTriageAccepted(Mode.PRODUCTION, false)).isEqualTo(CandidateStatus.QUEUED);
        assertThat(StateMachine.onTriageAccepted(Mode.PRODUCTION, true)).isEqualTo(CandidateStatus.BLOCKED);

        assertThat(StateMachine.onPromotionFromStaged(false)).isEqualTo(CandidateStatus.QUEUED);
        assertThat(StateMachine.onPromotionFromStaged(true)).isEqualTo(CandidateStatus.BLOCKED);
    }
}
