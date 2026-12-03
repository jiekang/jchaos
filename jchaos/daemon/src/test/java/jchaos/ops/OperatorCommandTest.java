package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jchaos.ops.OperatorCommand.Invalid;
import jchaos.ops.OperatorCommand.Name;
import jchaos.ops.OperatorCommand.Parsed;
import jchaos.ops.OperatorCommand.Valid;
import org.junit.jupiter.api.Test;

/** WP3.3: the schema {@code jchaos.command.v1} of architecture 14.4, as {@link OperatorCommand#parse} enforces it. */
class OperatorCommandTest {

    static final String ID = "01HZX3K9M2Q7R8S5T6V4W1Y0AB";
    static final String TS = "2026-03-01T10:00:00Z";

    static String json(String schema, String id, String ts, String command, String args) {
        return """
                {"schema":"%s","id":"%s","ts":"%s","command":"%s","args":%s}"""
                .formatted(schema, id, ts, command, args);
    }

    static String json(String command, String args) {
        return json(OperatorCommand.SCHEMA, ID, TS, command, args);
    }

    private static OperatorCommand valid(String json) {
        Parsed parsed = OperatorCommand.parse(json);
        assertThat(parsed).isInstanceOf(Valid.class);
        return ((Valid) parsed).command();
    }

    private static Invalid invalid(String json) {
        Parsed parsed = OperatorCommand.parse(json);
        assertThat(parsed).isInstanceOf(Invalid.class);
        return (Invalid) parsed;
    }

    @Test
    void everyCommandOfTheSchemaParses() {
        assertThat(valid(json("pause", "{}")).command()).isEqualTo(Name.PAUSE);
        assertThat(valid(json("resume", "{}")).command()).isEqualTo(Name.RESUME);
        assertThat(valid(json("scan-now", "{}")).command()).isEqualTo(Name.SCAN_NOW);
        assertThat(valid(json("gc", "{}")).command()).isEqualTo(Name.GC);
        assertThat(valid(json("cancel", "{\"bug_id\":\"JDK-8212345\"}")).args())
                .containsExactly(Map.entry("bug_id", "JDK-8212345"));
        OperatorCommand verify =
                valid(json("release-verify", "{\"tag\":\"jdk-11.0.30\",\"branch\":\"release/11.0.30\"}"));
        assertThat(verify.command()).isEqualTo(Name.RELEASE_VERIFY);
        assertThat(verify.args()).containsEntry("tag", "jdk-11.0.30").containsEntry("branch", "release/11.0.30");
    }

    @Test
    void theParsedFieldsAreTheOnesOfTheFile() {
        OperatorCommand command = valid(json("pause", "{}"));

        assertThat(command.id()).isEqualTo(ID);
        assertThat(command.ts()).isEqualTo(Instant.parse(TS));
        assertThat(command.args()).isEmpty();
    }

    @Test
    void theTimestampMayCarryAnOffset() {
        assertThat(valid(json(OperatorCommand.SCHEMA, ID, "2026-03-01T12:00:00+02:00", "pause", "{}")).ts())
                .isEqualTo(Instant.parse(TS));
    }

    @Test
    void theWireNamesAreTheSchemaEnum() {
        assertThat(List.of(Name.values()).stream().map(Name::wire))
                .containsExactly("pause", "resume", "cancel", "scan-now", "release-verify", "gc");
    }

    @Test
    void idsAreUlidsWhoseFirstCharacterIsAtMostSeven() {
        assertThat(OperatorCommand.isId(ID)).isTrue();
        assertThat(OperatorCommand.isId("71HZX3K9M2Q7R8S5T6V4W1Y0AB")).isTrue();
        assertThat(OperatorCommand.isId("81HZX3K9M2Q7R8S5T6V4W1Y0AB")).isFalse();
        assertThat(OperatorCommand.isId("01hzx3k9m2q7r8s5t6v4w1y0ab")).isFalse();
        assertThat(OperatorCommand.isId("01HZX3K9M2Q7R8S5T6V4W1Y0A")).isFalse();
        assertThat(OperatorCommand.isId("01HZX3K9M2Q7R8S5T6V4W1Y0ABC")).isFalse();
        assertThat(OperatorCommand.isId("01HZX3K9M2Q7R8S5T6V4W1Y0AI")).isFalse();
        assertThat(OperatorCommand.isId("01HZX3K9M2Q7R8S5T6V4W1Y0AU")).isFalse();
        assertThat(OperatorCommand.isId("")).isFalse();
    }

    @Test
    void textThatIsNotJsonIsInvalid() {
        Invalid invalid = invalid("this is not json");

        assertThat(invalid.reason()).isEqualTo("not valid JSON");
        assertThat(invalid.id()).isEmpty();
        assertThat(invalid.command()).isEmpty();
    }

    @Test
    void anEmptyDocumentAndANonObjectAreInvalid() {
        assertThat(invalid("").reason()).isEqualTo("not a JSON object");
        assertThat(invalid("[]").reason()).isEqualTo("not a JSON object");
        assertThat(invalid("\"pause\"").reason()).isEqualTo("not a JSON object");
    }

    @Test
    void aWrongSchemaIsInvalid() {
        assertThat(invalid(json("jchaos.command.v2", ID, TS, "pause", "{}")).reason())
                .contains(OperatorCommand.SCHEMA);
    }

    @Test
    void anUnknownCommandIsInvalidAndEchoed() {
        Invalid invalid = invalid(json("reboot", "{}"));

        assertThat(invalid.reason()).isEqualTo("unknown command");
        assertThat(invalid.command()).contains("reboot");
        assertThat(invalid.id()).contains(ID);
    }

    @Test
    void aCommandNameIsCaseSensitiveAndUsesTheHyphen() {
        assertThat(invalid(json("PAUSE", "{}")).reason()).isEqualTo("unknown command");
        assertThat(invalid(json("scan_now", "{}")).reason()).isEqualTo("unknown command");
    }

    @Test
    void aLongCommandTextIsCutBeforeItIsEchoed() {
        Invalid invalid = invalid(json("x".repeat(500), "{}"));

        assertThat(invalid.command()).hasValueSatisfying(text -> assertThat(text).hasSize(OperatorCommand.MAX_ECHO));
    }

    @Test
    void aBadIdIsInvalidAndNotEchoed() {
        Invalid invalid = invalid(json(OperatorCommand.SCHEMA, "not-a-ulid", TS, "pause", "{}"));

        assertThat(invalid.reason()).isEqualTo("id is not a ULID");
        assertThat(invalid.id()).isEmpty();
        assertThat(invalid.command()).contains("pause");
    }

    @Test
    void aBadTimestampIsInvalid() {
        assertThat(invalid(json(OperatorCommand.SCHEMA, ID, "yesterday", "pause", "{}")).reason())
                .isEqualTo("ts is not a date-time");
        assertThat(invalid(json(OperatorCommand.SCHEMA, ID, "2026-03-01T10:00:00", "pause", "{}")).reason())
                .isEqualTo("ts is not a date-time");
    }

    @Test
    void aMissingFieldIsInvalid() {
        String noArgs = """
                {"schema":"jchaos.command.v1","id":"%s","ts":"%s","command":"pause"}""".formatted(ID, TS);

        assertThat(invalid(noArgs).reason()).isEqualTo("missing field: args");
    }

    @Test
    void anUnknownFieldIsInvalid() {
        String extra = """
                {"schema":"jchaos.command.v1","id":"%s","ts":"%s","command":"pause","args":{},"force":true}"""
                .formatted(ID, TS);

        assertThat(invalid(extra).reason()).isEqualTo("unknown field");
    }

    @Test
    void argsMustBeAnObject() {
        assertThat(invalid(json("pause", "[]")).reason()).isEqualTo("args is not an object");
        assertThat(invalid(json("pause", "null")).reason()).isEqualTo("args is not an object");
    }

    @Test
    void pauseResumeScanNowAndGcTakeNoArguments() {
        for (String command : List.of("pause", "resume", "scan-now", "gc")) {
            assertThat(invalid(json(command, "{\"bug_id\":\"JDK-8212345\"}")).reason())
                    .as(command)
                    .isEqualTo(command + " takes no args");
        }
    }

    @Test
    void cancelNeedsExactlyOneBugId() {
        for (String args : List.of(
                "{}",
                "{\"bug_id\":\"8212345\"}",
                "{\"bug_id\":\"JDK-82\"}",
                "{\"bug_id\":\"JDK-8212345; rm -rf /\"}",
                "{\"bug_id\":12}",
                "{\"bug_id\":\"JDK-8212345\",\"force\":\"yes\"}")) {
            assertThat(invalid(json("cancel", args)).reason()).as(args).contains("cancel needs args.bug_id");
        }
    }

    @Test
    void releaseVerifyNeedsATagAndAReleaseBranch() {
        for (String args : List.of(
                "{}",
                "{\"tag\":\"jdk-11.0.30\"}",
                "{\"tag\":\"\",\"branch\":\"release/11.0.30\"}",
                "{\"tag\":\"jdk-11.0.30\",\"branch\":\"master\"}",
                "{\"tag\":\"jdk-11.0.30\",\"branch\":\"release/\"}",
                "{\"tag\":\"jdk-11.0.30\",\"branch\":\"release/11.0.30\",\"x\":\"y\"}")) {
            assertThat(invalid(json("release-verify", args)).reason())
                    .as(args)
                    .contains("release-verify needs args.tag and args.branch");
        }
    }

    @Test
    void theErrorOfAnInvalidDocumentNeverContainsItsContent() {
        Invalid invalid = invalid(json("cancel", "{\"bug_id\":\"JDK-8212345; echo ghp_0123456789abcdefghijklmnopqrstuvwxyz\"}"));

        assertThat(invalid.reason()).doesNotContain("ghp_");
        assertThat(invalid.id()).isEqualTo(Optional.of(ID));
    }
}
