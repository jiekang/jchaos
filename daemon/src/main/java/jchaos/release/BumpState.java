package jchaos.release;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** The {@code state} of a {@code release_bump:<tag>} record (architecture 5.4.2 and 14.2). */
public enum BumpState {
    OPENED("opened"),
    MERGED("merged"),
    CLOSED("closed");

    private final String wire;

    BumpState(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String wire() {
        return wire;
    }

    @JsonCreator
    public static BumpState fromWire(String value) {
        for (BumpState state : values()) {
            if (state.wire.equals(value)) {
                return state;
            }
        }
        throw new IllegalArgumentException("unknown release bump state: " + value);
    }
}
