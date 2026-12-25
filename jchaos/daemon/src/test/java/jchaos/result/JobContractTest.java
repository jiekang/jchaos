package jchaos.result;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jchaos.git.GitIdentity;
import jchaos.model.JobKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The schema cases of architecture 7.3 and 14.3, against the schemas of the skills folder. */
class JobContractTest {

    static final String SHA = "0123456789abcdef0123456789abcdef01234567";
    static final String SHA2 = "fedcba9876543210fedcba9876543210fedcba98";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** A valid document of {@code base} after {@code change}. */
    static String edit(String base, Consumer<ObjectNode> change) {
        try {
            ObjectNode node = (ObjectNode) JSON.readTree(base);
            change.accept(node);
            return JSON.writeValueAsString(node);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- job.json

    static final String REVIEW_JOB = """
            {"schema":"jchaos.job.v1","job_id":"01JABCDEF0123456789XYZ0123","kind":"review","bug_id":"JDK-8212345",
             "attempt":1,"build_jobs":5,"timeout_min":60,"upstream_commit":"%s","branch":"backport/JDK-8212345-fix-npe",
             "base_sha":"%s","head_sha":"%s","pr_number":12,"test_targets":["test/jdk/java/util/HashMap/Foo.java"],
             "feedback":[{"source":"review","file":"review-1234567.md"}]}""".formatted(SHA, SHA2, SHA);

    @Test
    void theExampleOfTheDocumentIsAValidReviewJob() {
        assertThat(JobContract.validateJob(REVIEW_JOB)).isEmpty();
    }

    @Test
    void everyKindHasAValidJobInput() {
        JobInput triage = JobInput.of("01J0", JobKind.TRIAGE, "JDK-8212345", 1, 4, 30, SHA);
        JobInput author = JobInput.of("01J0", JobKind.AUTHOR, "JDK-8212345", 1, 4, 30, SHA).withBranch("backport/x", SHA2);
        JobInput review = author.withPr(SHA, 12);
        review = new JobInput("01J0", JobKind.REVIEW, "JDK-8212345", 2, 4, 30, SHA, review.branch(), review.baseSha(),
                review.headSha(), review.prNumber(), java.util.Optional.of(List.of("a.java")), java.util.OptionalInt.empty(),
                java.util.Optional.empty());
        JobInput fix = new JobInput("01J0", JobKind.FIX, "JDK-8212345", 1, 4, 30, SHA, review.branch(), review.baseSha(),
                review.headSha(), review.prNumber(), java.util.Optional.empty(), java.util.OptionalInt.empty(),
                java.util.Optional.empty())
                .withFix(2, List.of(new JobInput.Feedback("ci", "ci-failure.log")));

        for (JobInput input : List.of(triage, author, review, fix)) {
            assertThat(JobContract.validateJob(input.toJson())).as(input.kind().wire()).isEmpty();
        }
    }

    @Test
    void theJobInputJsonUsesTheSchemaKeys() throws IOException {
        JobInput fix = JobInput.of("01J0", JobKind.FIX, "JDK-8212345", 3, 4, 30, SHA)
                .withBranch("b", SHA2)
                .withPr(SHA, 7)
                .withFix(0, List.of(new JobInput.Feedback("conflict", "conflict.txt")));

        var tree = JSON.readTree(fix.toJson());

        assertThat(tree.get("schema").asText()).isEqualTo("jchaos.job.v1");
        assertThat(tree.get("kind").asText()).isEqualTo("fix");
        assertThat(tree.get("ci_retriggers_left").asInt()).isZero();
        assertThat(tree.get("feedback").get(0).get("file").asText()).isEqualTo("conflict.txt");
        assertThat(tree.has("test_targets")).isFalse();
    }

    static Stream<Arguments> invalidJobs() {
        return Stream.of(
                Arguments.of("schema const", (Consumer<ObjectNode>) n -> n.put("schema", "jchaos.job.v2")),
                Arguments.of("release kind", (Consumer<ObjectNode>) n -> n.put("kind", "release")),
                Arguments.of("bug id", (Consumer<ObjectNode>) n -> n.put("bug_id", "JDK-123")),
                Arguments.of("attempt zero", (Consumer<ObjectNode>) n -> n.put("attempt", 0)),
                Arguments.of("build jobs zero", (Consumer<ObjectNode>) n -> n.put("build_jobs", 0)),
                Arguments.of("timeout zero", (Consumer<ObjectNode>) n -> n.put("timeout_min", 0)),
                Arguments.of("short sha", (Consumer<ObjectNode>) n -> n.put("upstream_commit", "abc")),
                Arguments.of("upper-case sha", (Consumer<ObjectNode>) n -> n.put("base_sha", SHA.toUpperCase())),
                Arguments.of("missing job id", (Consumer<ObjectNode>) n -> n.remove("job_id")),
                Arguments.of("review without branch", (Consumer<ObjectNode>) n -> n.remove("branch")),
                Arguments.of("review without base", (Consumer<ObjectNode>) n -> n.remove("base_sha")),
                Arguments.of("review without head", (Consumer<ObjectNode>) n -> n.remove("head_sha")),
                Arguments.of("review without pr", (Consumer<ObjectNode>) n -> n.remove("pr_number")),
                Arguments.of("review without test targets", (Consumer<ObjectNode>) n -> n.remove("test_targets")),
                Arguments.of("fix without retriggers", (Consumer<ObjectNode>) n -> {
                    n.put("kind", "fix");
                    n.putArray("feedback");
                }),
                Arguments.of("fix without feedback", (Consumer<ObjectNode>) n -> {
                    n.put("kind", "fix");
                    n.put("ci_retriggers_left", 1);
                    n.remove("feedback");
                }),
                Arguments.of("negative retriggers", (Consumer<ObjectNode>) n -> {
                    n.put("kind", "fix");
                    n.put("ci_retriggers_left", -1);
                }),
                Arguments.of("feedback source", (Consumer<ObjectNode>) n -> n.putArray("feedback")
                        .addObject()
                        .put("source", "human")
                        .put("file", "x")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidJobs")
    void rejectsAnInvalidJobInput(String name, Consumer<ObjectNode> change) {
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, change))).as(name).isNotEmpty();
    }

    @Test
    void gitIdentityIsOptionalAndValidatedWhenPresent() {
        assertThat(JobContract.validateJob(REVIEW_JOB)).isEmpty();
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.putObject("git_identity")
                        .put("name", "jchaos-app[bot]")
                        .put("email", "42+jchaos-app[bot]@users.noreply.github.com"))))
                .isEmpty();
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.putObject("git_identity").put("name", "x"))))
                .as("no email")
                .isNotEmpty();
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.putObject("git_identity")
                        .put("name", "a<b")
                        .put("email", "x@y"))))
                .as("angle bracket in the name")
                .isNotEmpty();
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.putObject("git_identity")
                        .put("name", "a\nb")
                        .put("email", "x@y"))))
                .as("newline in the name")
                .isNotEmpty();
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.putObject("git_identity")
                        .put("name", "")
                        .put("email", "x@y"))))
                .as("empty name")
                .isNotEmpty();
    }

    @Test
    void theJobInputJsonCarriesTheGitIdentityOnlyWhenItHasOne() throws IOException {
        JobInput author = JobInput.of("01J0", JobKind.AUTHOR, "JDK-8212345", 1, 4, 30, SHA).withBranch("b", SHA2);
        GitIdentity bot = GitIdentity.forBot("jchaos-app", 42L);

        assertThat(JSON.readTree(author.toJson()).has("git_identity")).isFalse();
        assertThat(author.effectiveGitIdentity()).isEqualTo(GitIdentity.DEFAULT);

        JobInput withIdentity = author.withGitIdentity(bot);
        var tree = JSON.readTree(withIdentity.toJson());
        assertThat(tree.get("git_identity").get("name").asText()).isEqualTo("jchaos-app[bot]");
        assertThat(tree.get("git_identity").get("email").asText()).isEqualTo(bot.email());
        assertThat(withIdentity.effectiveGitIdentity()).isEqualTo(bot);
        assertThat(JobContract.validateJob(withIdentity.toJson())).isEmpty();
        // the other with-methods keep it
        assertThat(withIdentity.withPr(SHA, 3).gitIdentity()).contains(bot);
        assertThat(withIdentity.withFix(1, List.of()).gitIdentity()).contains(bot);
    }

    @Test
    void jobInputIgnoresUnknownFields() {
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.put("future_field", true)))).isEmpty();
    }

    @Test
    void aTriageJobNeedsNoBranch() {
        String triage = """
                {"schema":"jchaos.job.v1","job_id":"j","kind":"triage","bug_id":"JDK-8212345","attempt":1,
                 "build_jobs":1,"timeout_min":5,"upstream_commit":"%s"}""".formatted(SHA);
        assertThat(JobContract.validateJob(triage)).isEmpty();
    }

    // ---- result.json

    static final String AUTHOR_READY = """
            {"schema":"jchaos.result.v1","kind":"author","bug_id":"JDK-8212345","outcome":"READY","head_sha":"%s",
             "summary":"Backported cleanly.","adaptations":["context"],"build":{"status":"pass","log":"build.log"},
             "tests":{"status":"pass","targets":["a.java"],"log":"jtreg.log"}}""".formatted(SHA);
    static final String TRIAGE_ACCEPT = """
            {"schema":"jchaos.result.v1","kind":"triage","bug_id":"JDK-8212345","outcome":"ACCEPT","security":false,
             "summary":"Clean fix."}""";
    static final String REVIEW_APPROVE = """
            {"schema":"jchaos.result.v1","kind":"review","bug_id":"JDK-8212345","outcome":"APPROVE","summary":"Good.",
             "tests":{"status":"pass","targets":["a.java"]},
             "findings":[{"severity":"minor","file":"a.java","note":"nit"}]}""";
    static final String REVIEW_CHANGES = """
            {"schema":"jchaos.result.v1","kind":"review","bug_id":"JDK-8212345","outcome":"REQUEST_CHANGES","summary":"No.",
             "findings":[{"severity":"blocker","file":"a.java","note":"wrong"}]}""";
    static final String FIX_CI_UNRELATED = """
            {"schema":"jchaos.result.v1","kind":"fix","bug_id":"JDK-8212345","outcome":"CI_UNRELATED","summary":"Flaky."}""";

    @Test
    void validResultsOfEveryKindPass() {
        assertThat(JobContract.validateResult(AUTHOR_READY)).isEmpty();
        assertThat(JobContract.validateResult(TRIAGE_ACCEPT)).isEmpty();
        assertThat(JobContract.validateResult(REVIEW_APPROVE)).isEmpty();
        assertThat(JobContract.validateResult(REVIEW_CHANGES)).isEmpty();
        assertThat(JobContract.validateResult(FIX_CI_UNRELATED)).isEmpty();
    }

    static Stream<Arguments> invalidResults() {
        return Stream.of(
                Arguments.of("triage without security", TRIAGE_ACCEPT, (Consumer<ObjectNode>) n -> n.remove("security")),
                Arguments.of("triage with an author outcome", TRIAGE_ACCEPT, (Consumer<ObjectNode>) n -> n.put("outcome", "READY")),
                Arguments.of("author with a triage outcome", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("outcome", "ACCEPT")),
                Arguments.of("author CI_UNRELATED", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("outcome", "CI_UNRELATED")),
                Arguments.of("review READY", REVIEW_APPROVE, (Consumer<ObjectNode>) n -> n.put("outcome", "READY")),
                Arguments.of("unknown outcome", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("outcome", "UNSURE")),
                Arguments.of("unknown kind", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("kind", "release")),
                Arguments.of("wrong schema", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("schema", "x")),
                Arguments.of("no summary", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.remove("summary")),
                Arguments.of("empty summary", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("summary", "")),
                Arguments.of("long summary", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("summary", "x".repeat(4001))),
                Arguments.of("bad bug id", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("bug_id", "8212345")),
                Arguments.of("READY without head_sha", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.remove("head_sha")),
                Arguments.of("READY without build", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.remove("build")),
                Arguments.of("READY with a failed build", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.putObject("build").put("status", "fail")),
                Arguments.of("bad head_sha", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("head_sha", "HEAD")),
                Arguments.of("REQUEST_CHANGES without findings", REVIEW_CHANGES, (Consumer<ObjectNode>) n -> n.remove("findings")),
                Arguments.of("REQUEST_CHANGES with empty findings", REVIEW_CHANGES, (Consumer<ObjectNode>) n -> n.putArray("findings")),
                Arguments.of("REJECT without findings", REVIEW_CHANGES, (Consumer<ObjectNode>) n -> {
                    n.put("outcome", "REJECT");
                    n.remove("findings");
                }),
                Arguments.of("APPROVE without tests", REVIEW_APPROVE, (Consumer<ObjectNode>) n -> n.remove("tests")),
                Arguments.of("APPROVE with failed tests", REVIEW_APPROVE, (Consumer<ObjectNode>) n -> n.putObject("tests").put("status", "fail")),
                Arguments.of("APPROVE with a major finding", REVIEW_APPROVE, (Consumer<ObjectNode>) n -> n.putArray("findings")
                        .addObject()
                        .put("severity", "major")
                        .put("file", "a")
                        .put("note", "n")),
                Arguments.of("finding without note", REVIEW_CHANGES, (Consumer<ObjectNode>) n -> ((ObjectNode) n.get("findings").get(0)).remove("note")),
                Arguments.of("prerequisites on READY", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001")),
                Arguments.of("prerequisite with bad commit", TRIAGE_ACCEPT, (Consumer<ObjectNode>) n -> n.putArray("prerequisites")
                        .addObject()
                        .put("bug_id", "JDK-8200001")
                        .put("commit", "short")),
                Arguments.of("prerequisite with extra key", TRIAGE_ACCEPT, (Consumer<ObjectNode>) n -> n.putArray("prerequisites")
                        .addObject()
                        .put("bug_id", "JDK-8200001")
                        .put("why", "x")),
                Arguments.of("eleven prerequisites", TRIAGE_ACCEPT, (Consumer<ObjectNode>) n -> {
                    var list = n.putArray("prerequisites");
                    for (int i = 0; i < 11; i++) {
                        list.addObject().put("bug_id", "JDK-820000" + (i % 10));
                    }
                }),
                Arguments.of("tests status", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.putObject("tests").put("status", "maybe")),
                Arguments.of("51 adaptations", AUTHOR_READY, (Consumer<ObjectNode>) n -> {
                    var list = n.putArray("adaptations");
                    for (int i = 0; i < 51; i++) {
                        list.add("a");
                    }
                }),
                Arguments.of("long adaptation", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.putArray("adaptations").add("x".repeat(2001))),
                Arguments.of("201 test targets", AUTHOR_READY, (Consumer<ObjectNode>) n -> {
                    var tests = n.putObject("tests").put("status", "pass");
                    var list = tests.putArray("targets");
                    for (int i = 0; i < 201; i++) {
                        list.add("t");
                    }
                }),
                Arguments.of("long test target", AUTHOR_READY, (Consumer<ObjectNode>) n ->
                        n.putObject("tests").put("status", "pass").putArray("targets").add("x".repeat(301))),
                Arguments.of("build log with a path", AUTHOR_READY, (Consumer<ObjectNode>) n ->
                        n.putObject("build").put("status", "pass").put("log", "../../etc/passwd")),
                Arguments.of("build log with a space", AUTHOR_READY, (Consumer<ObjectNode>) n ->
                        n.putObject("build").put("status", "pass").put("log", "build log")),
                Arguments.of("tests log with a path", AUTHOR_READY, (Consumer<ObjectNode>) n ->
                        n.putObject("tests").put("status", "pass").put("log", "/workspace/job/jtreg.log")),
                Arguments.of("long log name", AUTHOR_READY, (Consumer<ObjectNode>) n ->
                        n.putObject("build").put("status", "pass").put("log", "a".repeat(65))),
                Arguments.of("101 findings", REVIEW_CHANGES, (Consumer<ObjectNode>) n -> {
                    var list = n.putArray("findings");
                    for (int i = 0; i < 101; i++) {
                        list.addObject().put("severity", "minor").put("file", "a").put("note", "n");
                    }
                }),
                Arguments.of("long finding note", REVIEW_CHANGES, (Consumer<ObjectNode>) n ->
                        ((ObjectNode) n.get("findings").get(0)).put("note", "x".repeat(4001))),
                Arguments.of("long finding file", REVIEW_CHANGES, (Consumer<ObjectNode>) n ->
                        ((ObjectNode) n.get("findings").get(0)).put("file", "x".repeat(501))));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidResults")
    void rejectsAnInvalidResult(String name, String base, Consumer<ObjectNode> change) {
        assertThat(JobContract.validateResult(edit(base, change))).as(name).isNotEmpty();
    }

    @Test
    void prerequisitesAreAllowedWithAcceptAndCannotBackport() {
        String accept = edit(TRIAGE_ACCEPT, n -> n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001"));
        assertThat(JobContract.validateResult(accept)).isEmpty();

        String cannot = edit(AUTHOR_READY, n -> {
            n.put("outcome", "CANNOT_BACKPORT");
            n.remove("head_sha");
            n.remove("build");
            n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001").put("commit", SHA2);
        });
        assertThat(JobContract.validateResult(cannot)).isEmpty();
    }

    @Test
    void malformedDocumentsAreReportedNotThrown() {
        assertThat(JobContract.validateResult("{not json")).containsExactly("document is not valid JSON");
        assertThat(JobContract.validateResult("[]")).containsExactly("document is not a JSON object");
        assertThat(JobContract.validateResult("")).hasSize(1);
        assertThat(JobContract.validateJob("null")).hasSize(1);
        assertThat(JobContract.validateResult("x".repeat(JobContract.MAX_DOCUMENT_BYTES + 1))).hasSize(1);
    }

    @Test
    void violationsAreShortAndNameThePath() {
        List<String> problems = JobContract.validateResult(edit(AUTHOR_READY, n -> n.put("summary", "")));

        assertThat(problems).isNotEmpty().allSatisfy(p -> assertThat(p.length()).isLessThanOrEqualTo(203));
        assertThat(String.join("\n", problems)).contains("summary");
    }

    @Test
    void parsesAValidResultIntoTheModel() {
        JobResult result = JobContract.parseResult(AUTHOR_READY);

        assertThat(result.kind()).isEqualTo(JobKind.AUTHOR);
        assertThat(result.bugId()).isEqualTo("JDK-8212345");
        assertThat(result.outcome()).isEqualTo(Outcome.READY);
        assertThat(result.headSha()).contains(SHA);
        assertThat(result.summary()).isEqualTo("Backported cleanly.");
        assertThat(result.adaptations()).containsExactly("context");
        assertThat(result.build()).contains(new JobResult.Build("pass", java.util.Optional.of("build.log")));
        assertThat(result.tests().orElseThrow().targets()).containsExactly("a.java");
        assertThat(result.security()).isEmpty();
        assertThat(result.prerequisites()).isEmpty();

        JobResult triage = JobContract.parseResult(
                edit(TRIAGE_ACCEPT, n -> n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001").put("commit", SHA2)));
        assertThat(triage.security()).contains(false);
        assertThat(triage.prerequisites()).containsExactly(new JobResult.Prerequisite("JDK-8200001", java.util.Optional.of(SHA2)));

        JobResult review = JobContract.parseResult(REVIEW_CHANGES);
        assertThat(review.findings()).containsExactly(new JobResult.Finding("blocker", "a.java", "wrong"));
    }

    @Test
    void parsingAnInvalidResultThrows() {
        assertThatThrownBy(() -> JobContract.parseResult("{}")).isInstanceOf(IllegalArgumentException.class);
    }
}
