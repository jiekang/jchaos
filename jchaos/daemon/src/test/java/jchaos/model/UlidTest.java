package jchaos.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class UlidTest {

    private static Clock at(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }

    @Test
    void generatesWellFormedIds() {
        String id = new Ulid(at(Instant.parse("2027-01-19T02:00:00Z"))).next();

        assertThat(id).hasSize(26);
        assertThat(Ulid.isValid(id)).isTrue();
    }

    @Test
    void timestampPrefixIsTheEpochMillisecondsInCrockfordBase32() {
        // 1 ms after the epoch: the 48-bit timestamp is 1, so the 10 character prefix is 000000000001
        assertThat(new Ulid(at(Instant.ofEpochMilli(1))).next()).startsWith("0000000001");
        assertThat(new Ulid(at(Instant.ofEpochMilli(32))).next()).startsWith("0000000010");
    }

    @Test
    void idsSortByCreationTime() {
        String earlier = new Ulid(at(Instant.parse("2027-01-19T02:00:00Z"))).next();
        String later = new Ulid(at(Instant.parse("2027-01-19T02:00:01Z"))).next();

        assertThat(earlier).isLessThan(later);
    }

    @Test
    void idsInTheSameMillisecondDiffer() {
        Ulid ulid = new Ulid(at(Instant.parse("2027-01-19T02:00:00Z")));
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            ids.add(ulid.next());
        }

        assertThat(ids).hasSize(1000);
    }

    @Test
    void rejectsMalformedIds() {
        assertThat(Ulid.isValid(null)).isFalse();
        assertThat(Ulid.isValid("short")).isFalse();
        assertThat(Ulid.isValid("01JABCDEF0123456789XYZ")).isFalse(); // 22 characters
        assertThat(Ulid.isValid("0000000000000000000000000I")).isFalse(); // I is not Crockford
        assertThat(Ulid.isValid("80000000000000000000000000")).isFalse(); // overflows 128 bits
    }
}
