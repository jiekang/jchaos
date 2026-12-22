package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Arrays;
import java.util.Set;
import jchaos.github.GatewayOperation.Category;
import org.junit.jupiter.api.Test;

class GatewayContractTest {

    @Test
    void labelVocabularyMatchesArchitecture43() {
        assertThat(Labels.ALL)
                .containsExactlyInAnyOrder(
                        "backport",
                        "status:discovered",
                        "status:staged",
                        "status:excluded",
                        "status:blocked",
                        "status:queued",
                        "status:authoring",
                        "status:pr-open",
                        "status:reviewing",
                        "status:fixing",
                        "status:merged",
                        "status:closed",
                        "status:failed",
                        "review:approved",
                        "ci:safe-to-merge",
                        "cpu-security",
                        "jchaos-paused");
    }

    @Test
    void humanLabelsAreNotSystemOwned() {
        assertThat(Labels.isSystemOwned("status:merged")).isTrue();
        assertThat(Labels.isSystemOwned("ci:safe-to-merge")).isTrue();
        assertThat(Labels.isSystemOwned("cpu-security")).isTrue();
        assertThat(Labels.isSystemOwned("some-human-label")).isFalse();
        assertThat(Labels.isSystemOwned("jchaos-paused")).isFalse();
    }

    @Test
    void settingLabelsRejectsHumanLabels() {
        Labels.requireSystemOwned(Set.of("backport", "status:merged", "review:approved"));
        assertThatThrownBy(() -> Labels.requireSystemOwned(Set.of("backport", "some-human-label")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("some-human-label");
        assertThatThrownBy(() -> Labels.requireSystemOwned(Set.of("jchaos-paused")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void stageModeRefusesExactlyTheCodeOperations() {
        // stage mode refuses exactly the operations that change code, refs, PRs, reviews or merges (architecture 3.5.1)
        assertThat(Arrays.stream(GatewayOperation.values())
                        .filter(op -> op.category() == Category.CODE)
                        .map(Enum::name))
                .containsExactlyInAnyOrder(
                        "PUSH_BRANCH",
                        "PUSH_TAG",
                        "DELETE_BRANCH",
                        "ENSURE_PULL",
                        "UPDATE_PULL",
                        "CLOSE_PULL",
                        "SET_PULL_LABELS",
                        "POST_REVIEW",
                        "MERGE_PULL",
                        "UPDATE_BRANCH",
                        "RERUN_FAILED_JOBS");
        assertThat(GatewayOperation.LIST_ISSUES.isWrite()).isFalse();
        assertThat(GatewayOperation.ENSURE_ISSUE.isWrite()).isTrue();
        assertThat(GatewayOperation.ENSURE_LABEL.category()).isEqualTo(Category.LEDGER);
    }
}
