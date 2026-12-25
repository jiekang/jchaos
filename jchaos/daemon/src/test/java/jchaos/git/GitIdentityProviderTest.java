package jchaos.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import jchaos.github.GitHubCredentials;
import jchaos.github.GitHubUnavailableException;
import org.junit.jupiter.api.Test;

class GitIdentityProviderTest {

    /** Credentials that count the bot user lookups. */
    private static final class FakeCredentials implements GitHubCredentials {
        final Kind kind;
        final Supplier<Optional<BotUser>> bot;
        final AtomicInteger lookups = new AtomicInteger();

        FakeCredentials(Kind kind, Supplier<Optional<BotUser>> bot) {
            this.kind = kind;
            this.bot = bot;
        }

        @Override
        public String token() {
            throw new AssertionError("the identity must not need a token");
        }

        @Override
        public void invalidate() {}

        @Override
        public Kind kind() {
            return kind;
        }

        @Override
        public Optional<String> botLogin() {
            throw new AssertionError("not used");
        }

        @Override
        public Optional<BotUser> botUser() {
            lookups.incrementAndGet();
            return bot.get();
        }

        @Override
        public Optional<Installation> installation() {
            return Optional.empty();
        }

        @Override
        public List<String> secretValues() {
            return List.of();
        }
    }

    @Test
    void patModeReturnsTheDefaultWithoutLookingUpAnything() {
        FakeCredentials credentials = new FakeCredentials(GitHubCredentials.Kind.PAT, Optional::empty);

        assertThat(new GitIdentityProvider(credentials).identity()).isEqualTo(GitIdentity.DEFAULT);
        assertThat(credentials.lookups).hasValue(0);
    }

    @Test
    void appModeResolvesTheBotUserLazilyAndCachesIt() {
        FakeCredentials credentials = new FakeCredentials(
                GitHubCredentials.Kind.APP, () -> Optional.of(new GitHubCredentials.BotUser("jchaos-app", "42")));
        GitIdentityProvider provider = new GitIdentityProvider(credentials);
        assertThat(credentials.lookups).hasValue(0);

        GitIdentity first = provider.identity();
        GitIdentity second = provider.identity();

        assertThat(first.name()).isEqualTo("jchaos-app[bot]");
        assertThat(first.email()).isEqualTo("42+jchaos-app[bot]@users.noreply.github.com");
        assertThat(second).isSameAs(first);
        assertThat(credentials.lookups).hasValue(1);
    }

    @Test
    void anOutageIsNotCachedAndIsRetriedOnTheNextCall() {
        AtomicInteger calls = new AtomicInteger();
        FakeCredentials credentials = new FakeCredentials(GitHubCredentials.Kind.APP, () -> {
            if (calls.getAndIncrement() == 0) {
                throw new GitHubUnavailableException("GitHub is down", null);
            }
            return Optional.of(new GitHubCredentials.BotUser("app", "7"));
        });
        GitIdentityProvider provider = new GitIdentityProvider(credentials);

        assertThatThrownBy(provider::identity).isInstanceOf(GitHubUnavailableException.class);
        assertThat(provider.identity().name()).isEqualTo("app[bot]");
    }

    @Test
    void anInvalidBotUserIsAnOutageNotAWrongIdentity() {
        FakeCredentials credentials = new FakeCredentials(
                GitHubCredentials.Kind.APP, () -> Optional.of(new GitHubCredentials.BotUser("Bad<Slug>", "42")));

        assertThatThrownBy(() -> new GitIdentityProvider(credentials).identity())
                .isInstanceOf(GitHubUnavailableException.class);

        FakeCredentials badId = new FakeCredentials(
                GitHubCredentials.Kind.APP, () -> Optional.of(new GitHubCredentials.BotUser("app", "4x2")));
        assertThatThrownBy(() -> new GitIdentityProvider(badId).identity())
                .isInstanceOf(GitHubUnavailableException.class);
    }

    @Test
    void anAppWithoutABotUserIsAnOutage() {
        FakeCredentials credentials = new FakeCredentials(GitHubCredentials.Kind.APP, Optional::empty);

        assertThatThrownBy(() -> new GitIdentityProvider(credentials).identity())
                .isInstanceOf(GitHubUnavailableException.class);
    }
}
