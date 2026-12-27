package jchaos.supervisor.classify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalInt;
import jchaos.model.JobKind;
import jchaos.supervisor.classify.Classification.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The table of architecture 7.5.1 and the order of 7.5.2 step 4, with the fixture streams of the stub {@code bob}
 * (shapes read from the Bob Shell 2.1.0 source, architecture 7.2.2). A fixture {@code <name>.jsonl} is {@code bob.jsonl};
 * an optional {@code <name>.stderr} is the container's stderr.
 */
class BobOutcomeClassifierTest {

    private static final String LIMIT_ERROR =
            "{\"type\":\"error\",\"timestamp\":\"2026-12-02T10:00:00.000Z\",\"severity\":\"error\","
                    + "\"message\":\"The task reached the maximum of 99 turns.\"}";

    private static List<String> fixture(String name) {
        try {
            return Files.readAllLines(Path.of("src/test/resources/bob-fixtures", name + ".jsonl")).stream()
                    .filter(line -> !line.isBlank())
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String stderr(String name) {
        Path file = Path.of("src/test/resources/bob-fixtures", name + ".stderr");
        try {
            return Files.exists(file) ? Files.readString(file) : "";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Facts facts(JobKind kind, int exit, ResultState result, String stream) {
        return new Facts(kind, false, false, OptionalInt.of(exit), result, fixture(stream), stderr(stream));
    }

    private static Classification withStderr(String stderr) {
        return BobOutcomeClassifier.classify(
                new Facts(JobKind.AUTHOR, false, false, OptionalInt.of(1), ResultState.MISSING, List.of(), stderr));
    }

    private static Classification classify(int exit, ResultState result, String stream) {
        return BobOutcomeClassifier.classify(facts(JobKind.AUTHOR, exit, result, stream));
    }

    private static void assertFailed(Classification c, String reason) {
        assertThat(c.verdict()).isEqualTo(Verdict.FAILED);
        assertThat(c.failureReason()).contains(reason);
        assertThat(c.consumesAttempt()).isTrue();
        assertThat(c.pausesDispatcher()).isFalse();
    }

    @Test
    void exitZeroWithAValidResultSucceeds() {
        Classification c = classify(0, ResultState.VALID, "success");

        assertThat(c.verdict()).isEqualTo(Verdict.SUCCEEDED);
        assertThat(c.failureReason()).isEmpty();
        assertThat(c.consumesAttempt()).isFalse();
        assertThat(c.pausesDispatcher()).isFalse();
    }

    @Test
    void aSuccessIsNotUndoneByNoisyEventsOrAChildThatWasOomKilled() {
        assertThat(BobOutcomeClassifier.classify(new Facts(
                                JobKind.AUTHOR, false, true, OptionalInt.of(0), ResultState.VALID, fixture("auth-error"), "ECONNREFUSED"))
                        .verdict())
                .isEqualTo(Verdict.SUCCEEDED);
    }

    @Test
    void theTimeoutComesFirstWhateverElseIsTrue() {
        Facts facts = new Facts(
                JobKind.AUTHOR, true, true, OptionalInt.empty(), ResultState.VALID, fixture("auth-error"), "");

        assertFailed(BobOutcomeClassifier.classify(facts), "TIMEOUT");
        assertFailed(
                BobOutcomeClassifier.classify(new Facts(
                        JobKind.RELEASE, true, false, OptionalInt.of(137), ResultState.MISSING, List.of(), "")),
                "TIMEOUT");
    }

    @Test
    void oomIsRecognisedByTheFlagAndByExit137() {
        assertFailed(BobOutcomeClassifier.classify(
                new Facts(JobKind.AUTHOR, false, true, OptionalInt.of(1), ResultState.MISSING, fixture("success"), "")),
                "OOM_KILLED");
        assertFailed(classify(137, ResultState.MISSING, "empty"), "OOM_KILLED");
        // OOM wins over a Bob error that the killed process may have written before.
        assertFailed(classify(137, ResultState.MISSING, "auth-error"), "OOM_KILLED");
    }

    @ParameterizedTest
    @CsvSource({"auth-error", "outage", "network-error", "rate-limit"})
    void bobAuthenticationAndOutageErrorsAreInfrastructureFaults(String stream) {
        for (ResultState state : ResultState.values()) {
            for (int exit : new int[] {1, 0}) {
                if (exit == 0 && state == ResultState.VALID) {
                    continue; // that is a success
                }
                Classification c = classify(exit, state, stream);

                assertThat(c.verdict()).as("%s exit %d %s", stream, exit, state).isEqualTo(Verdict.BOB_UNAVAILABLE);
                assertThat(c.failureReason()).contains("BOB_UNAVAILABLE");
                assertThat(c.consumesAttempt()).isFalse();
                assertThat(c.pausesDispatcher()).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"limit-turns", "limit-cost", "limit-with-code"})
    void aTurnOrCostLimitIsLimitReached(String stream) {
        assertFailed(classify(1, ResultState.MISSING, stream), "LIMIT_REACHED");
        assertFailed(classify(1, ResultState.VALID, stream), "LIMIT_REACHED");
        // Bob Shell 2.1.0 ends a limit with a normal result event, so the process most likely exits 0.
        assertFailed(classify(0, ResultState.MISSING, stream), "LIMIT_REACHED");
        assertFailed(classify(0, ResultState.INVALID, stream), "LIMIT_REACHED");
    }

    @Test
    void anOtherwiseUnexplainedNonZeroExitNamesTheCode() {
        assertFailed(classify(3, ResultState.MISSING, "empty"), "NON_ZERO_EXIT_3");
        assertFailed(classify(139, ResultState.MISSING, "success"), "NON_ZERO_EXIT_139");
        assertFailed(classify(1, ResultState.VALID, "unknown-error"), "NON_ZERO_EXIT_1");
    }

    @Test
    void exitZeroWithoutAValidResultIsInvalidResult() {
        assertFailed(classify(0, ResultState.MISSING, "success"), "INVALID_RESULT");
        assertFailed(classify(0, ResultState.INVALID, "success"), "INVALID_RESULT");
        assertFailed(classify(0, ResultState.INVALID, "empty"), "INVALID_RESULT");
    }

    @Test
    void onlyTheLastEventCounts() {
        // An error that Bob recovered from, truncated tails, and prose that merely mentions a signature say nothing.
        assertFailed(classify(1, ResultState.MISSING, "recovered-error"), "NON_ZERO_EXIT_1");
        assertFailed(classify(1, ResultState.MISSING, "truncated"), "NON_ZERO_EXIT_1");
        assertFailed(classify(1, ResultState.MISSING, "message-mentions-auth"), "NON_ZERO_EXIT_1");
        assertFailed(classify(1, ResultState.MISSING, "garbage"), "NON_ZERO_EXIT_1");
    }

    @Test
    void onlyTheTailOfALongStreamIsLookedAt() {
        String message = "{\"type\":\"message\",\"role\":\"assistant\",\"content\":\"x\"}";
        String result = "{\"type\":\"result\",\"status\":\"success\"}";

        // A long stream before the error does not matter.
        List<String> longBefore = new java.util.ArrayList<>(java.util.Collections.nCopies(100, message));
        longBefore.add(LIMIT_ERROR);
        // The error is outside the window once enough result events follow it.
        List<String> pushedOut = new java.util.ArrayList<>(List.of(LIMIT_ERROR));
        pushedOut.addAll(java.util.Collections.nCopies(BobOutcomeClassifier.MAX_EVENTS, result));

        assertFailed(
                BobOutcomeClassifier.classify(
                        new Facts(JobKind.AUTHOR, false, false, OptionalInt.of(1), ResultState.MISSING, longBefore, "")),
                "LIMIT_REACHED");
        assertFailed(
                BobOutcomeClassifier.classify(
                        new Facts(JobKind.AUTHOR, false, false, OptionalInt.of(1), ResultState.MISSING, pushedOut, "")),
                "NON_ZERO_EXIT_1");
    }

    @Test
    void theRealLimitWordingsOfBobShell210AreRecognised() {
        for (String message : List.of(
                "The task reached the maximum of 99 turns.",
                "The task reached the maximum of 1 turn.",
                "The task reached the cost limit of 50 (spent: 50.01).")) {
            String event = "{\"type\":\"error\",\"severity\":\"error\",\"message\":\"" + message + "\"}";

            assertFailed(
                    BobOutcomeClassifier.classify(new Facts(
                            JobKind.AUTHOR, false, false, OptionalInt.of(0), ResultState.MISSING, List.of(event), "")),
                    "LIMIT_REACHED");
        }
    }

    @Test
    void theContainersOwnStderrCountsForBobsErrorLinesAndPlainTransportFailures() {
        assertThat(withStderr("FetchError: connect ECONNREFUSED 10.0.0.1:443").verdict())
                .isEqualTo(Verdict.BOB_UNAVAILABLE);
        for (String line : List.of(
                "Error: Request Failed. Invalid or expired API key.",
                "Error: Request Failed. Authentication failed. Sign in again.",
                "Error: Connection Failed. Unable to connect to Bob's backend service. Check your network connection.",
                "Error: Server Error. Bob's backend service is experiencing issues. Please try again.",
                "Error: Rate Limit Exceeded. Too many requests. Please wait a moment and try again.",
                "Error: Bob API key is required. Set BOB_API_KEY environment variable.",
                "warning: something else\n\u001b[1m\u001b[31mError: Server Error. Bob's backend service is down\u001b[39m")) {
            assertThat(withStderr(line).verdict()).as(line).isEqualTo(Verdict.BOB_UNAVAILABLE);
        }
    }

    @Test
    void stderrProseThatMerelyMentionsASignatureIsNotAnOutage() {
        assertFailed(withStderr("authentication of the user failed in the build"), "NON_ZERO_EXIT_1");
        // Not at the start of a line: a tool's output that quotes Bob's wording.
        assertFailed(withStderr("make[1]: note: expected Error: Server Error. in the log"), "NON_ZERO_EXIT_1");
        // Another Bob error that is not an outage: a plain request failure of the agent's own.
        assertFailed(withStderr("Error: Request Failed. Request too large"), "NON_ZERO_EXIT_1");
    }

    @Test
    void anEventErrorOfALimitBeatsAnOutageLineOnStderr() {
        Facts facts = new Facts(JobKind.AUTHOR, false, false, OptionalInt.of(0), ResultState.MISSING,
                List.of(LIMIT_ERROR), "Error: Server Error. Bob's backend service is down");

        assertFailed(BobOutcomeClassifier.classify(facts), "LIMIT_REACHED");
    }

    @Test
    void outageErrorsConsistentlyYieldBobUnavailable() {
        assertThat(BobOutcomeClassifier.classify(facts(JobKind.AUTHOR, 1, ResultState.MISSING, "outage")).verdict())
                .isEqualTo(Verdict.BOB_UNAVAILABLE);
    }

    @Test
    void theReleaseKindIsJudgedByItsExitCodeAlone() {
        Facts pass = new Facts(JobKind.RELEASE, false, false, OptionalInt.of(0), ResultState.MISSING, List.of(), "");
        Facts fail = new Facts(JobKind.RELEASE, false, false, OptionalInt.of(1), ResultState.VALID, fixture("auth-error"), "");
        Facts oom = new Facts(JobKind.RELEASE, false, true, OptionalInt.of(137), ResultState.MISSING, List.of(), "");

        assertThat(BobOutcomeClassifier.classify(pass).verdict()).isEqualTo(Verdict.SUCCEEDED);
        assertFailed(BobOutcomeClassifier.classify(fail), "NON_ZERO_EXIT_1");
        assertFailed(BobOutcomeClassifier.classify(oom), "OOM_KILLED");
    }

    @ParameterizedTest
    @CsvSource({"TRIAGE", "AUTHOR", "REVIEW", "FIX"})
    void everyAgentKindIsClassifiedTheSame(JobKind kind) {
        assertThat(BobOutcomeClassifier.classify(facts(kind, 1, ResultState.MISSING, "limit-turns")).failureReason())
                .contains("LIMIT_REACHED");
        assertThat(BobOutcomeClassifier.classify(facts(kind, 1, ResultState.MISSING, "outage")).verdict())
                .isEqualTo(Verdict.BOB_UNAVAILABLE);
    }

    @Test
    void factsRejectAnImpossibleCombination() {
        assertThatThrownBy(() -> new Facts(JobKind.AUTHOR, false, false, OptionalInt.empty(), ResultState.MISSING, List.of(), ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Classification(Verdict.FAILED, java.util.Optional.empty()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
