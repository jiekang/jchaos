package jchaos.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

    /** The command `id` pattern of architecture 14.4 and {@link Ulid#isValid} accept exactly the same strings. */
    @Test
    void agreesWithTheCommandIdPatternOfTheDocument() throws IOException {
        String doc = Files.readString(Path.of("../docs/architecture/data-formats.md"));
        Matcher m = Pattern.compile("\"id\":\\s+\\{ \"type\": \"string\", \"pattern\": \"([^\"]+)\" \\}").matcher(doc);
        assertThat(m.find()).as("command id pattern in 14.4").isTrue();
        Pattern documented = Pattern.compile(m.group(1));

        String generated = new Ulid(at(Instant.parse("2027-01-19T02:00:00Z"))).next();
        List<String> samples = List.of(
                generated,
                "00000000000000000000000000",
                "7ZZZZZZZZZZZZZZZZZZZZZZZZZ",
                "80000000000000000000000000",
                "ZZZZZZZZZZZZZZZZZZZZZZZZZZ",
                "0000000000000000000000000I",
                "0000000000000000000000000l",
                "000000000000000000000000U0",
                "0000000000000000000000000",
                "000000000000000000000000000",
                "");
        for (String sample : samples) {
            assertThat(documented.matcher(sample).matches())
                    .as(sample)
                    .isEqualTo(Ulid.isValid(sample));
        }
    }
}
