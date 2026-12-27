package jchaos.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class RefAllowlistTest {

    private final RefAllowlist allowlist = new RefAllowlist("master", "release/");

    @Test
    void allowsValidPushBranches() {
        allowlist.requirePushBranchAllowed("backport/JDK-8212345-fix", true);
        allowlist.requirePushBranchAllowed("backport/JDK-8212345-fix", false);
        allowlist.requirePushBranchAllowed("release-prep/11.0.34", true);
        allowlist.requirePushBranchAllowed("release-prep/11.0.34", false);
        allowlist.requirePushBranchAllowed("release/jdk-11.0.34-ga-abc1234", false);
    }

    @Test
    void refusesReleaseBranchPushWithFastForward() {
        assertThatThrownBy(() -> allowlist.requirePushBranchAllowed("release/jdk-11.0.34-ga-abc1234", true))
                .isInstanceOf(RefNotAllowedException.class);
    }

    @Test
    void refusesDisallowedBranches() {
        assertThatThrownBy(() -> allowlist.requirePushBranchAllowed("master", false))
                .isInstanceOf(RefNotAllowedException.class);
        assertThatThrownBy(() -> allowlist.requirePushBranchAllowed("jchaos", false))
                .isInstanceOf(RefNotAllowedException.class);
        assertThatThrownBy(() -> allowlist.requirePushBranchAllowed("feature/foo", false))
                .isInstanceOf(RefNotAllowedException.class);
        assertThatThrownBy(() -> allowlist.requirePushBranchAllowed("main", false))
                .isInstanceOf(RefNotAllowedException.class);
    }

    @Test
    void allowsValidReleaseTags() {
        allowlist.requirePushTagAllowed("jdk-11.0.34-ga");
        allowlist.requirePushTagAllowed("jdk-11.0.35-ga");
    }

    @Test
    void refusesInvalidTags() {
        assertThatThrownBy(() -> allowlist.requirePushTagAllowed("v1.0.0/../bad"))
                .isInstanceOf(RefNotAllowedException.class);
        assertThatThrownBy(() -> allowlist.requirePushTagAllowed("-bad-tag"))
                .isInstanceOf(RefNotAllowedException.class);
    }

    @Test
    void allowsValidBranchDeletion() {
        allowlist.requireDeleteBranchAllowed("backport/JDK-8212345-fix");
        allowlist.requireDeleteBranchAllowed("release-prep/11.0.34");
    }

    @Test
    void refusesDisallowedBranchDeletion() {
        assertThatThrownBy(() -> allowlist.requireDeleteBranchAllowed("release/jdk-11.0.34-ga-abc1234"))
                .isInstanceOf(RefNotAllowedException.class);
        assertThatThrownBy(() -> allowlist.requireDeleteBranchAllowed("master"))
                .isInstanceOf(RefNotAllowedException.class);
        assertThatThrownBy(() -> allowlist.requireDeleteBranchAllowed("jchaos"))
                .isInstanceOf(RefNotAllowedException.class);
    }

    @Test
    void validatesRefFormatRules() {
        assertThat(RefAllowlist.isValidRefName("master")).isTrue();
        assertThat(RefAllowlist.isValidRefName("backport/JDK-8212345-fix")).isTrue();
        assertThat(RefAllowlist.isValidRefName("release/jdk-11.0.34-ga")).isTrue();

        assertThat(RefAllowlist.isValidRefName("")).isFalse();
        assertThat(RefAllowlist.isValidRefName(null)).isFalse();
        assertThat(RefAllowlist.isValidRefName("/master")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master/")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master//sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master..sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("-master")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master.lock")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master/sub.lock")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master~1")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master^1")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master:sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master?sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master*sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master[sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master\\sub")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master@{1}")).isFalse();
        assertThat(RefAllowlist.isValidRefName("@")).isFalse();
        assertThat(RefAllowlist.isValidRefName("master ")).isFalse();
    }
}
