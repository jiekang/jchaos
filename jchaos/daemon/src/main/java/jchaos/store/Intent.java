package jchaos.store;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The intent-first protocol around an external side effect (architecture 3.4.5, implementation guide phase 3): look up
 * the object, record an {@code intent} event, make the call, then record {@code intent_done}. A crash between the two
 * events leaves an unpaired intent that {@link StateReader#openIntents()} returns to the recovery pass, which looks the
 * object up by its deterministic {@code target} name and either adopts or repeats it.
 *
 * <p>Pairing uses the id of the {@code intent} event: {@code intent_done} carries it in the {@code intent} detail
 * field. Both events are written with {@link Durability#FULL}, because the intent must survive the crash that the
 * protocol exists for.
 */
public final class Intent {

    /** The detail field of an {@code intent_done} event that holds the id of its {@code intent} event. */
    public static final String INTENT_FIELD = "intent";

    private final StateStore store;
    private final long eventId;
    private final String action;
    private final String target;
    private final Optional<String> bugId;
    private final Optional<String> jobId;

    private Intent(
            StateStore store, long eventId, String action, String target, Optional<String> bugId, Optional<String> jobId) {
        this.store = store;
        this.eventId = eventId;
        this.action = action;
        this.target = target;
        this.bugId = bugId;
        this.jobId = jobId;
    }

    /**
     * Records the {@code intent} event.
     *
     * @param action the operation, for example {@code create_pr}
     * @param target the deterministic name of the object, for example a branch name or a marker
     */
    public static Intent begin(
            StateStore store, String action, String target, Optional<String> bugId, Optional<String> jobId) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("action", action);
        detail.put("target", target);
        long id = store.write(
                Durability.FULL,
                writer -> writer.appendEvent(new NewEvent(EventTypes.INTENT, bugId, jobId, detail)));
        return new Intent(store, id, action, target, bugId, jobId);
    }

    /** The id of the {@code intent} event. */
    public long eventId() {
        return eventId;
    }

    /** Records the {@code intent_done} event. @param result a short outcome such as {@code created} or {@code adopted} */
    public void done(String result) {
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put(INTENT_FIELD, eventId);
        detail.put("action", action);
        detail.put("target", target);
        detail.put("result", result);
        store.write(
                Durability.FULL,
                writer -> writer.appendEvent(new NewEvent(EventTypes.INTENT_DONE, bugId, jobId, detail)));
    }
}
