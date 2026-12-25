package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class GitIdentityTest {

    @Test
    void defaultIsTheFixedJchaosIdentity() {
        assertThat(GitIdentity.DEFAULT.name()).isEqualTo("jchaos").isEqualTo(GitCommand.IDENTITY_NAME);
        assertThat(GitIdentity.DEFAULT.email()).isEqualTo("jchaos@users.noreply.github.com").isEqualTo(GitCommand.IDENTITY_EMAIL);
    }

    @Test
    void forBotBuildsTheGitHubAppForm() {
        GitIdentity identity = GitIdentity.forBot("jchaos-app", 123456L);

        assertThat(identity.name()).isEqualTo("jchaos-app[bot]");
        assertThat(identity.email()).isEqualTo("123456+jchaos-app[bot]@users.noreply.github.com");
    }

    @Test
    void forBotRejectsABadSlugOrUserId() {
        assertThatThrownBy(() -> GitIdentity.forBot("Bad Slug", 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitIdentity.forBot("a<b", 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitIdentity.forBot("a\nb", 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitIdentity.forBot("", 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitIdentity.forBot(null, 1L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitIdentity.forBot("app", 0L)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GitIdentity.forBot("app", -5L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theConstructorRejectsForbiddenCharactersAndBlanks() {
        for (String bad : new String[] {"a<b", "a>b", "a\nb", "a\rb", "a\0b", "", "  ", null}) {
            assertThatThrownBy(() -> new GitIdentity(bad, "x@users.noreply.github.com"))
                    .as("name %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new GitIdentity("jchaos", bad))
                    .as("email %s", bad)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void errorMessagesDoNotEchoTheValue() {
        assertThatThrownBy(() -> new GitIdentity("evil<x>", "a@b"))
                .hasMessageNotContaining("evil");
    }
}
