package jchaos.release;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** The {@code state} of a {@code release:<tag>} record (architecture 5.4 and 14.2). */
public enum ReleaseState {
    /** A due entry that was superseded by a later due entry. */
    MISSED("missed"),
    /** The release branch is pushed at {@code base_sha}. */
    CUT("cut"),
    /** The release job and the CI run of the branch are running or being waited for. */
    VERIFYING("verifying"),
    /** The tag was created and pushed. */
    TAGGED("tagged"),
    /** The release job or the CI run failed. No tag. Only {@code release-verify} moves it on. */
    VERIFICATION_FAILED("verification_failed"),
    /** The tag name exists on {@code origin} at a different commit. A dead end. */
    TAG_CONFLICT("tag_conflict");

    private final String wire;

    ReleaseState(String wire) {
        this.wire = wire;
    }

    @JsonValue
    public String wire() {
        return wire;
    }

    @JsonCreator
    public static ReleaseState fromWire(String value) {
        for (ReleaseState state : values()) {
            if (state.wire.equals(value)) {
                return state;
            }
        }
        throw new IllegalArgumentException("unknown release state: " + value);
    }
}
