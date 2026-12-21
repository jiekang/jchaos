package jchaos.store;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import jchaos.model.CandidateStatus;
import jchaos.model.JobKind;
import jchaos.model.JobState;
import jchaos.model.TriageVerdict;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The document is the contract (implementation guide 13.5.6): the constants of the code must match the tables and the
 * DDL of architecture 14, in both directions. A new event type or key therefore has to be added to the document first.
 */
class EventCatalogueTest {

    private static final Path DATA_FORMATS = Path.of("../docs/architecture/data-formats.md");
    private static final Pattern BACKTICKED = Pattern.compile("`([^`]+)`");

    private static String doc;

    @BeforeAll
    static void readDocument() throws IOException {
        doc = Files.readString(DATA_FORMATS);
    }

    @Test
    void eventTypesMatchTheCatalogueInBothDirections() {
        Set<String> documented = new TreeSet<>();
        for (String row : tableRows(section("## 14.5 ", "\n## "))) {
            // | Group | `type`, `type` | Written when | detail |
            String[] cells = row.split("\\|", -1);
            Matcher m = BACKTICKED.matcher(cells[2]);
            while (m.find()) {
                documented.add(m.group(1));
            }
        }

        assertThat(constants(EventTypes.class)).containsExactlyInAnyOrderElementsOf(documented);
    }

    @Test
    void syncKeysMatchTheTable() {
        Set<String> documented = new TreeSet<>();
        for (String row : tableRows(section("## 14.2 ", "\n## "))) {
            Matcher m = BACKTICKED.matcher(row.split("\\|", -1)[1]);
            while (m.find()) {
                documented.add(m.group(1));
            }
        }
        Set<String> keys = new TreeSet<>(constants(SyncKeys.class));
        // the keyed families are documented as release:<tag>, release_bump:<tag> and published:<bug_id>
        assertThat(keys.remove(SyncKeys.RELEASE_PREFIX)).isTrue();
        assertThat(keys.remove(SyncKeys.RELEASE_BUMP_PREFIX)).isTrue();
        assertThat(keys.remove(SyncKeys.PUBLISHED_PREFIX)).isTrue();
        assertThat(documented.remove("release:<tag>")).isTrue();
        assertThat(documented.remove("release_bump:<tag>")).isTrue();
        assertThat(documented.remove("published:<bug_id>")).isTrue();

        assertThat(keys).containsExactlyInAnyOrderElementsOf(documented);
        assertThat(SyncKeys.published("JDK-8300001")).isEqualTo("published:JDK-8300001");
        assertThat(SyncKeys.release("jdk-11.0.34-ga")).isEqualTo("release:jdk-11.0.34-ga");
        assertThat(SyncKeys.releaseBump("jdk-11.0.34-ga")).isEqualTo("release_bump:jdk-11.0.34-ga");
    }

    @Test
    void enumsMatchTheCheckConstraints() {
        assertThat(ddlValues("status")).containsExactlyInAnyOrderElementsOf(wire(CandidateStatus.values()));
        // V1 lists the kinds of the original schema; V2 rebuilds jobs with ci-assess added
        assertThat(ddlValues("kind")).containsExactlyInAnyOrderElementsOf(wire(JobKind.values()).stream()
                .filter(k -> !k.equals("ci-assess"))
                .toList());
        assertThat(quoted(checkList(migrationV2(), "kind")))
                .containsExactlyInAnyOrderElementsOf(wire(JobKind.values()));
        assertThat(ddlValues("state")).containsExactlyInAnyOrderElementsOf(wire(JobState.values()));

        Matcher verdict = Pattern.compile("triage_verdict\\s+TEXT CHECK \\(triage_verdict IN \\(([^)]*)\\)\\)")
                .matcher(doc);
        assertThat(verdict.find()).isTrue();
        assertThat(quoted(verdict.group(1)))
                .containsExactlyInAnyOrderElementsOf(Arrays.stream(TriageVerdict.values())
                        .map(TriageVerdict::wire)
                        .toList());
    }

    @Test
    void activeJobStatesMatchTheUniqueIndex() {
        Matcher index = Pattern.compile("jobs_one_active ON jobs \\(bug_id, kind\\)\\s+WHERE state IN \\(([^)]*)\\)")
                .matcher(doc);
        assertThat(index.find()).isTrue();

        assertThat(Arrays.stream(JobState.values())
                        .filter(JobState::isActive)
                        .map(JobState::wire)
                        .toList())
                .containsExactlyInAnyOrderElementsOf(quoted(index.group(1)));
    }

    // ---- helpers

    private static String section(String start, String end) {
        int from = doc.indexOf(start);
        assertThat(from).as("section " + start).isNotNegative();
        int to = doc.indexOf(end, from + start.length());
        return to < 0 ? doc.substring(from) : doc.substring(from, to);
    }

    /** The data rows of the first table of {@code text}, without header and separator. */
    private static List<String> tableRows(String text) {
        List<String> rows = text.lines().filter(l -> l.startsWith("|")).toList();
        assertThat(rows.size()).isGreaterThan(2);
        return rows.subList(2, rows.size());
    }

    private static List<String> constants(Class<?> type) {
        return Arrays.stream(type.getFields())
                .filter(f -> Modifier.isStatic(f.getModifiers()) && f.getType() == String.class)
                .map(EventCatalogueTest::value)
                .collect(Collectors.toList());
    }

    private static String value(Field field) {
        try {
            return (String) field.get(null);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> ddlValues(String column) {
        return quoted(checkList(doc, column));
    }

    private static String checkList(String text, String column) {
        Matcher m = Pattern.compile(column + "\\s+TEXT NOT NULL CHECK \\(" + column + " IN \\(([^)]*)\\)\\)")
                .matcher(text);
        assertThat(m.find()).as("CHECK list of " + column).isTrue();
        return m.group(1);
    }

    private static String migrationV2() {
        try {
            return Files.readString(Path.of("src/main/resources/db/migration/V2__ci_assess.sql"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> quoted(String list) {
        Matcher m = Pattern.compile("'([^']+)'").matcher(list);
        List<String> values = new java.util.ArrayList<>();
        while (m.find()) {
            values.add(m.group(1));
        }
        return values;
    }

    private static <E extends Enum<E>> List<String> wire(E[] values) {
        return Arrays.stream(values).map(EventCatalogueTest::wireOf).toList();
    }

    private static String wireOf(Enum<?> value) {
        return switch (value) {
            case CandidateStatus s -> s.wire();
            case JobKind k -> k.wire();
            case JobState s -> s.wire();
            default -> throw new IllegalArgumentException(value.toString());
        };
    }
}
