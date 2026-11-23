package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class IntentTest {

    /** A store whose write transactions hand a recording writer to the work. */
    private static final class RecordingStore {
        final List<NewEvent> events = new ArrayList<>();
        final List<Durability> durabilities = new ArrayList<>();

        StateWriter writer = (StateWriter) Proxy.newProxyInstance(
                StateWriter.class.getClassLoader(), new Class<?>[] {StateWriter.class}, (proxy, method, args) -> {
                    if (method.getName().equals("appendEvent")) {
                        events.add((NewEvent) args[0]);
                        return (long) events.size();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });

        StateStore store = (StateStore) Proxy.newProxyInstance(
                StateStore.class.getClassLoader(), new Class<?>[] {StateStore.class}, (proxy, method, args) -> {
                    if (method.getName().equals("write")) {
                        durabilities.add((Durability) args[0]);
                        @SuppressWarnings("unchecked")
                        Function<StateWriter, Object> work = (Function<StateWriter, Object>) args[1];
                        return work.apply(writer);
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void beginWritesTheIntentAndDonePointsAtIt() {
        RecordingStore recording = new RecordingStore();

        Intent intent =
                Intent.begin(recording.store, "create_pr", "backport/JDK-8212345-x", Optional.of("JDK-8212345"), Optional.of("J1"));
        intent.done("created");

        assertThat(intent.eventId()).isEqualTo(1L);
        assertThat(recording.events).hasSize(2);

        NewEvent begin = recording.events.get(0);
        assertThat(begin.type()).isEqualTo(EventTypes.INTENT);
        assertThat(begin.bugId()).contains("JDK-8212345");
        assertThat(begin.jobId()).contains("J1");
        assertThat(begin.detail()).containsEntry("action", "create_pr").containsEntry("target", "backport/JDK-8212345-x");

        NewEvent done = recording.events.get(1);
        assertThat(done.type()).isEqualTo(EventTypes.INTENT_DONE);
        assertThat(done.detail())
                .containsEntry(Intent.INTENT_FIELD, 1L)
                .containsEntry("action", "create_pr")
                .containsEntry("target", "backport/JDK-8212345-x")
                .containsEntry("result", "created");
    }

    @Test
    void bothEventsAreDurable() {
        RecordingStore recording = new RecordingStore();

        Intent.begin(recording.store, "push_tag", "jdk-11.0.34-ga", Optional.empty(), Optional.empty())
                .done("pushed");

        assertThat(recording.durabilities).containsExactly(Durability.FULL, Durability.FULL);
    }
}
