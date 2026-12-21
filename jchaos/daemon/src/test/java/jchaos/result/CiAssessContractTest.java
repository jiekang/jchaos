package jchaos.result;

import static jchaos.result.JobContractTest.AUTHOR_READY;
import static jchaos.result.JobContractTest.FIX_CI_UNRELATED;
import static jchaos.result.JobContractTest.REVIEW_JOB;
import static jchaos.result.JobContractTest.SHA;
import static jchaos.result.JobContractTest.SHA2;
import static jchaos.result.JobContractTest.edit;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.function.Consumer;
import java.util.stream.Stream;
import jchaos.config.Confidence;
import jchaos.model.JobKind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The ci-assess cases of architecture 14.3 and 7.3, against the schemas of the skills folder. */
class CiAssessContractTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The job example of architecture 14.3. */
    static final String CI_ASSESS_JOB = """
            {"schema":"jchaos.job.v1","job_id":"01JABCDEF0123456789XYZ0456","kind":"ci-assess","bug_id":"JDK-8212345",
             "attempt":1,"timeout_min":30,"upstream_commit":"%s","branch":"backport/JDK-8212345-fix-npe",
             "base_sha":"%s","head_sha":"%s","pr_number":12,"ci_run_id":987654321,
             "feedback":[{"source":"ci","file":"ci-failure.log"},{"source":"ci","file":"ci-run.json"},
                         {"source":"ci","file":"ci-history.json"}]}""".formatted(SHA, SHA2, SHA);

    /** The result example of architecture 14.3. */
    static final String UNRELATED = """
            {"schema":"jchaos.result.v1","kind":"ci-assess","bug_id":"JDK-8212345","outcome":"UNRELATED","confidence":"HIGH",
             "summary":"Both failures are a runner timeout in an unrelated jtreg group; the same jobs fail on two other refs.",
             "failures":[{"job":"test (linux-x64, jdk/tier1 part 2)","verdict":"unrelated","category":"infrastructure",
                          "evidence":"java.net.SocketTimeoutException: Read timed out",
                          "note":"Fails the same way on backport/JDK-8200001-x."}]}""";

    static final String RELATED = edit(UNRELATED, n -> {
        n.put("outcome", "RELATED");
        n.put("confidence", "MEDIUM");
        failure(n, 0).put("verdict", "related").put("category", "caused-by-change");
    });

    static final String INCONCLUSIVE = edit(UNRELATED, n -> {
        n.put("outcome", "INCONCLUSIVE");
        n.put("confidence", "LOW");
        failure(n, 0).put("verdict", "unknown");
    });

    private static ObjectNode failure(ObjectNode result, int index) {
        return (ObjectNode) result.get("failures").get(index);
    }

    private static ObjectNode addFailure(ObjectNode result, String verdict) {
        return ((ArrayNode) result.get("failures"))
                .addObject()
                .put("job", "test (windows-x64, jdk/tier1 part 1)")
                .put("verdict", verdict)
                .put("category", "flaky-test")
                .put("evidence", "timed out")
                .put("note", "n");
    }

    // ---- job.json

    @Test
    void theJobExampleOfTheDocumentIsValid() {
        assertThat(JobContract.validateJob(CI_ASSESS_JOB)).isEmpty();
    }

    @Test
    void aCiAssessJobNeedsNoBuildJobsAndNoTestTargets() {
        assertThat(CI_ASSESS_JOB).doesNotContain("build_jobs", "test_targets");
        assertThat(JobContract.validateJob(CI_ASSESS_JOB)).isEmpty();
        // the other kinds still need build_jobs
        assertThat(JobContract.validateJob(edit(REVIEW_JOB, n -> n.remove("build_jobs"))))
                .isNotEmpty();
    }

    static Stream<Arguments> invalidJobs() {
        return Stream.of(
                Arguments.of("without the run", (Consumer<ObjectNode>) n -> n.remove("ci_run_id")),
                Arguments.of("run zero", (Consumer<ObjectNode>) n -> n.put("ci_run_id", 0)),
                Arguments.of("without the head", (Consumer<ObjectNode>) n -> n.remove("head_sha")),
                Arguments.of("without the base", (Consumer<ObjectNode>) n -> n.remove("base_sha")),
                Arguments.of("without the branch", (Consumer<ObjectNode>) n -> n.remove("branch")),
                Arguments.of("without the pr", (Consumer<ObjectNode>) n -> n.remove("pr_number")),
                Arguments.of("without the upstream commit", (Consumer<ObjectNode>) n -> n.remove("upstream_commit")),
                Arguments.of("feedback source", (Consumer<ObjectNode>) n -> ((ObjectNode) n.get("feedback").get(0))
                        .put("source", "human")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidJobs")
    void rejectsAnInvalidCiAssessJob(String name, Consumer<ObjectNode> change) {
        assertThat(JobContract.validateJob(edit(CI_ASSESS_JOB, change))).as(name).isNotEmpty();
    }

    @Test
    void theJobInputOfACiAssessJobIsValidAndHasNoBuildJobs() throws IOException {
        JobInput input = JobInput.of("01JABCDEF0123456789XYZ0456", JobKind.CI_ASSESS, "JDK-8212345", 1, 4, 30, SHA)
                .withBranch("backport/JDK-8212345-fix-npe", SHA2)
                .withPr(SHA, 12)
                .withCiRun(
                        987654321L,
                        List.of(
                                new JobInput.Feedback("ci", "ci-failure.log"),
                                new JobInput.Feedback("ci", "ci-run.json"),
                                new JobInput.Feedback("ci", "ci-history.json")));

        var tree = JSON.readTree(input.toJson());

        assertThat(JobContract.validateJob(input.toJson())).isEmpty();
        assertThat(tree.get("kind").asText()).isEqualTo("ci-assess");
        assertThat(tree.get("ci_run_id").asLong()).isEqualTo(987654321L);
        assertThat(tree.has("build_jobs")).isFalse();
        assertThat(tree.has("test_targets")).isFalse();
        assertThat(tree.get("feedback")).hasSize(3);
        assertThat(input.ciRunId()).hasValue(987654321L);
    }

    @Test
    void aFixJobMayCarryTheCiAssessmentFeedback() {
        JobInput fix = JobInput.of("01J0", JobKind.FIX, "JDK-8212345", 2, 4, 30, SHA)
                .withBranch("b", SHA2)
                .withPr(SHA, 7)
                .withFix(
                        1,
                        List.of(
                                new JobInput.Feedback("ci", "ci-failure.log"),
                                new JobInput.Feedback("ci-assessment", "ci-assessment.md")));

        assertThat(JobContract.validateJob(fix.toJson())).isEmpty();
    }

    @Test
    void ciRunIdIsOnlyForCiAssessJobsInTheOtherKindsItIsIgnoredByTheSchema() {
        // other kinds never write it; a fix job without it is unchanged
        JobInput fix = JobInput.of("01J0", JobKind.FIX, "JDK-8212345", 2, 4, 30, SHA)
                .withBranch("b", SHA2)
                .withPr(SHA, 7)
                .withFix(0, List.of(new JobInput.Feedback("conflict", "conflict.txt")));

        assertThat(fix.toJson()).doesNotContain("ci_run_id");
        assertThat(fix.ciRunId()).isEmpty();
    }

    // ---- result.json

    @Test
    void theResultExampleOfTheDocumentIsValid() {
        assertThat(JobContract.validateResult(UNRELATED)).isEmpty();
        assertThat(JobContract.validateResult(RELATED)).isEmpty();
        assertThat(JobContract.validateResult(INCONCLUSIVE)).isEmpty();
    }

    static Stream<Arguments> invalidResults() {
        return Stream.of(
                // required and forbidden fields
                Arguments.of("no confidence", UNRELATED, (Consumer<ObjectNode>) n -> n.remove("confidence")),
                Arguments.of("bad confidence", UNRELATED, (Consumer<ObjectNode>) n -> n.put("confidence", "VERY_HIGH")),
                Arguments.of("lower-case confidence", UNRELATED, (Consumer<ObjectNode>) n -> n.put("confidence", "high")),
                Arguments.of("no failures", UNRELATED, (Consumer<ObjectNode>) n -> n.remove("failures")),
                Arguments.of("empty failures", UNRELATED, (Consumer<ObjectNode>) n -> n.putArray("failures")),
                Arguments.of("head sha", UNRELATED, (Consumer<ObjectNode>) n -> n.put("head_sha", SHA)),
                Arguments.of("prerequisites", UNRELATED, (Consumer<ObjectNode>) n -> n.putArray("prerequisites")),
                Arguments.of("build", UNRELATED, (Consumer<ObjectNode>) n -> n.putObject("build").put("status", "pass")),
                Arguments.of("tests", UNRELATED, (Consumer<ObjectNode>) n -> n.putObject("tests")
                        .put("status", "pass")
                        .putArray("targets")),
                Arguments.of("no summary", UNRELATED, (Consumer<ObjectNode>) n -> n.remove("summary")),
                // the failure entries
                Arguments.of("failure without job", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).remove("job")),
                Arguments.of("failure with empty job", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("job", "")),
                Arguments.of("failure without verdict", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).remove("verdict")),
                Arguments.of("unknown verdict", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("verdict", "maybe")),
                Arguments.of("failure without category", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).remove("category")),
                Arguments.of("unknown category", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("category", "gremlins")),
                Arguments.of("underscored category", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("category", "flaky_test")),
                Arguments.of("failure without evidence", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).remove("evidence")),
                Arguments.of("empty evidence", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("evidence", "")),
                Arguments.of("501-character evidence", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("evidence", "e".repeat(501))),
                Arguments.of("failure without note", UNRELATED, (Consumer<ObjectNode>) n -> failure(n, 0).remove("note")),
                // outcome and verdicts
                Arguments.of("UNRELATED with a related verdict", UNRELATED, (Consumer<ObjectNode>) n -> addFailure(n, "related")),
                Arguments.of("UNRELATED with an unknown verdict", UNRELATED, (Consumer<ObjectNode>) n -> addFailure(n, "unknown")),
                Arguments.of("RELATED with no related verdict", RELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("verdict", "unrelated")),
                Arguments.of("RELATED with only an unknown verdict", RELATED, (Consumer<ObjectNode>) n -> failure(n, 0).put("verdict", "unknown")),
                Arguments.of("INCONCLUSIVE with no unknown verdict", INCONCLUSIVE, (Consumer<ObjectNode>) n -> failure(n, 0).put("verdict", "unrelated")),
                Arguments.of("INCONCLUSIVE with a related verdict", INCONCLUSIVE, (Consumer<ObjectNode>) n -> addFailure(n, "related")),
                // the outcomes of the other kinds
                Arguments.of("READY", UNRELATED, (Consumer<ObjectNode>) n -> n.put("outcome", "READY")),
                Arguments.of("CI_UNRELATED", UNRELATED, (Consumer<ObjectNode>) n -> n.put("outcome", "CI_UNRELATED")),
                Arguments.of("APPROVE", UNRELATED, (Consumer<ObjectNode>) n -> n.put("outcome", "APPROVE")),
                // the new fields on the other kinds
                Arguments.of("confidence on a fix", FIX_CI_UNRELATED, (Consumer<ObjectNode>) n -> n.put("confidence", "HIGH")),
                Arguments.of("failures on a fix", FIX_CI_UNRELATED, (Consumer<ObjectNode>) n -> n.set("failures", failuresOf(UNRELATED))),
                Arguments.of("confidence on an author", AUTHOR_READY, (Consumer<ObjectNode>) n -> n.put("confidence", "HIGH")),
                Arguments.of("UNRELATED on a fix", FIX_CI_UNRELATED, (Consumer<ObjectNode>) n -> n.put("outcome", "UNRELATED")),
                Arguments.of("RELATED on a fix", FIX_CI_UNRELATED, (Consumer<ObjectNode>) n -> n.put("outcome", "RELATED")),
                Arguments.of("INCONCLUSIVE on a review", FIX_CI_UNRELATED, (Consumer<ObjectNode>) n -> {
                    n.put("kind", "review");
                    n.put("outcome", "INCONCLUSIVE");
                }));
    }

    private static com.fasterxml.jackson.databind.JsonNode failuresOf(String result) {
        try {
            return JSON.readTree(result).get("failures");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidResults")
    void rejectsAnInvalidCiAssessResult(String name, String base, Consumer<ObjectNode> change) {
        assertThat(JobContract.validateResult(edit(base, change))).as(name).isNotEmpty();
    }

    @Test
    void evidenceOfExactlyFiveHundredCharactersIsValid() {
        assertThat(JobContract.validateResult(edit(UNRELATED, n -> failure(n, 0).put("evidence", "e".repeat(500)))))
                .isEmpty();
    }

    @Test
    void theCategoryIsNotTiedToTheVerdict() {
        for (String category : List.of("flaky-test", "infrastructure", "preexisting", "unrelated-area", "caused-by-change")) {
            for (String verdict : List.of("unrelated", "related", "unknown")) {
                String outcome = switch (verdict) {
                    case "unrelated" -> "UNRELATED";
                    case "related" -> "RELATED";
                    default -> "INCONCLUSIVE";
                };
                String result = edit(UNRELATED, n -> {
                    n.put("outcome", outcome);
                    failure(n, 0).put("verdict", verdict).put("category", category);
                });

                assertThat(JobContract.validateResult(result)).as(category + "/" + verdict).isEmpty();
            }
        }
    }

    @Test
    void severalFailuresAreTiedToTheOutcomeByTheirVerdicts() {
        // RELATED: one related is enough, the others may be anything
        assertThat(JobContract.validateResult(edit(RELATED, n -> {
                    addFailure(n, "unrelated");
                    addFailure(n, "unknown");
                })))
                .isEmpty();
        // INCONCLUSIVE: an unknown beside unrelated ones
        assertThat(JobContract.validateResult(edit(INCONCLUSIVE, n -> addFailure(n, "unrelated"))))
                .isEmpty();
        // UNRELATED: every verdict unrelated
        assertThat(JobContract.validateResult(edit(UNRELATED, n -> addFailure(n, "unrelated"))))
                .isEmpty();
    }

    @Test
    void theOtherKindsAreUnchanged() {
        assertThat(JobContract.validateResult(AUTHOR_READY)).isEmpty();
        assertThat(JobContract.validateResult(FIX_CI_UNRELATED)).isEmpty();
        assertThat(JobContract.validateJob(REVIEW_JOB)).isEmpty();
    }

    @Test
    void eachOutcomeIsParsedIntoTheModel() {
        JobResult unrelated = JobContract.parseResult(UNRELATED);

        assertThat(unrelated.kind()).isEqualTo(JobKind.CI_ASSESS);
        assertThat(unrelated.outcome()).isEqualTo(Outcome.UNRELATED);
        assertThat(unrelated.confidence()).contains(Confidence.HIGH);
        assertThat(unrelated.headSha()).isEmpty();
        assertThat(unrelated.build()).isEmpty();
        assertThat(unrelated.tests()).isEmpty();
        assertThat(unrelated.failures())
                .containsExactly(new JobResult.Failure(
                        "test (linux-x64, jdk/tier1 part 2)",
                        Verdict.UNRELATED,
                        FailureCategory.INFRASTRUCTURE,
                        "java.net.SocketTimeoutException: Read timed out",
                        "Fails the same way on backport/JDK-8200001-x."));

        JobResult related = JobContract.parseResult(RELATED);
        assertThat(related.outcome()).isEqualTo(Outcome.RELATED);
        assertThat(related.confidence()).contains(Confidence.MEDIUM);
        assertThat(related.failures()).singleElement().satisfies(f -> {
            assertThat(f.verdict()).isEqualTo(Verdict.RELATED);
            assertThat(f.category()).isEqualTo(FailureCategory.CAUSED_BY_CHANGE);
        });

        JobResult inconclusive = JobContract.parseResult(INCONCLUSIVE);
        assertThat(inconclusive.outcome()).isEqualTo(Outcome.INCONCLUSIVE);
        assertThat(inconclusive.confidence()).contains(Confidence.LOW);
        assertThat(inconclusive.failures()).singleElement().satisfies(f -> assertThat(f.verdict()).isEqualTo(Verdict.UNKNOWN));
    }

    @Test
    void everyCategoryAndVerdictWireValueRoundTrips() {
        for (FailureCategory category : FailureCategory.values()) {
            assertThat(FailureCategory.fromWire(category.wire())).isEqualTo(category);
        }
        for (Verdict verdict : Verdict.values()) {
            assertThat(Verdict.fromWire(verdict.wire())).isEqualTo(verdict);
        }
        assertThat(FailureCategory.FLAKY_TEST.wire()).isEqualTo("flaky-test");
        assertThat(FailureCategory.CAUSED_BY_CHANGE.wire()).isEqualTo("caused-by-change");
        assertThat(Verdict.UNKNOWN.wire()).isEqualTo("unknown");
    }

    @Test
    void theOtherKindsParseWithoutConfidenceOrFailures() {
        JobResult fix = JobContract.parseResult(FIX_CI_UNRELATED);

        assertThat(fix.confidence()).isEmpty();
        assertThat(fix.failures()).isEmpty();
    }

    // ---- the daemon's own checks

    private static final UpstreamCommits NO_UPSTREAM = new UpstreamCommits() {
        @Override
        public boolean isUpstream(String sha) {
            return false;
        }

        @Override
        public Optional<String> subject(String sha) {
            return Optional.empty();
        }
    };

    private static ResultContext ciAssess() {
        return new ResultContext(JobKind.CI_ASSESS, "JDK-8212345", Optional.empty(), OptionalInt.empty(), NO_UPSTREAM);
    }

    @Test
    void theCheckerAcceptsACiAssessResultForACiAssessJob() {
        ResultChecker.Checked checked = ResultChecker.check(UNRELATED, ciAssess());

        assertThat(checked.valid()).isTrue();
        assertThat(checked.result().orElseThrow().outcome()).isEqualTo(Outcome.UNRELATED);
    }

    @Test
    void theCheckerRejectsAKindMismatchInEitherDirection() {
        assertThat(ResultChecker.check(UNRELATED, new ResultContext(JobKind.FIX, "JDK-8212345", Optional.empty(), OptionalInt.of(1), NO_UPSTREAM))
                        .problems())
                .containsExactly("kind is ci-assess, the job is fix");
        assertThat(ResultChecker.check(JobContractTest.TRIAGE_ACCEPT, ciAssess()).problems())
                .containsExactly("kind is triage, the job is ci-assess");
    }

    @Test
    void theCheckerRejectsAnotherBug() {
        ResultContext other = new ResultContext(JobKind.CI_ASSESS, "JDK-8000001", Optional.empty(), OptionalInt.empty(), NO_UPSTREAM);

        assertThat(ResultChecker.check(UNRELATED, other).problems()).containsExactly("bug_id does not match the job");
    }
}
