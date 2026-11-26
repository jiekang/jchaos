package jchaos.result;

import static jchaos.result.JobContractTest.AUTHOR_READY;
import static jchaos.result.JobContractTest.FIX_CI_UNRELATED;
import static jchaos.result.JobContractTest.SHA;
import static jchaos.result.JobContractTest.SHA2;
import static jchaos.result.JobContractTest.TRIAGE_ACCEPT;
import static jchaos.result.JobContractTest.edit;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import jchaos.model.JobKind;
import org.junit.jupiter.api.Test;

/** The extra checks of architecture 14.3 and 5.3.1. */
class ResultCheckerTest {

    /** Upstream with one commit {@link JobContractTest#SHA2}: "JDK-8200001: prerequisite". */
    private static final UpstreamCommits UPSTREAM = new UpstreamCommits() {
        private final Map<String, String> subjects = Map.of(SHA2, "JDK-8200001: prerequisite", SHA, "JDK-8999999: other");

        @Override
        public boolean isUpstream(String sha) {
            return sha.equals(SHA2) || sha.equals(SHA);
        }

        @Override
        public Optional<String> subject(String sha) {
            return Optional.ofNullable(subjects.get(sha));
        }
    };

    private static ResultContext author() {
        return new ResultContext(JobKind.AUTHOR, "JDK-8212345", Optional.of(SHA), OptionalInt.empty(), UPSTREAM);
    }

    @Test
    void aMatchingResultIsAccepted() {
        ResultChecker.Checked checked = ResultChecker.check(AUTHOR_READY, author());

        assertThat(checked.valid()).isTrue();
        assertThat(checked.problems()).isEmpty();
        assertThat(checked.result().orElseThrow().headSha()).contains(SHA);
    }

    @Test
    void schemaProblemsComeFirstAndStopTheChecks() {
        ResultChecker.Checked checked = ResultChecker.check("{}", author());

        assertThat(checked.valid()).isFalse();
        assertThat(checked.problems()).isNotEmpty();
    }

    @Test
    void theKindMustBeTheJobsKind() {
        ResultContext fix = new ResultContext(JobKind.FIX, "JDK-8212345", Optional.of(SHA), OptionalInt.of(1), UPSTREAM);

        assertThat(ResultChecker.check(AUTHOR_READY, fix).problems()).containsExactly("kind is author, the job is fix");
    }

    @Test
    void theBugMustBeTheJobsBug() {
        ResultContext other = new ResultContext(JobKind.AUTHOR, "JDK-8000001", Optional.of(SHA), OptionalInt.empty(), UPSTREAM);

        assertThat(ResultChecker.check(AUTHOR_READY, other).problems()).containsExactly("bug_id does not match the job");
    }

    @Test
    void theHeadMustBeTheWorktreeHead() {
        ResultContext moved = new ResultContext(JobKind.AUTHOR, "JDK-8212345", Optional.of(SHA2), OptionalInt.empty(), UPSTREAM);

        assertThat(ResultChecker.check(AUTHOR_READY, moved).problems()).containsExactly("head_sha is not the worktree HEAD");
    }

    @Test
    void theHeadIsNotCheckedWhenTheWorktreeWasNotRead() {
        ResultContext unread = new ResultContext(JobKind.AUTHOR, "JDK-8212345", Optional.empty(), OptionalInt.empty(), UPSTREAM);

        assertThat(ResultChecker.check(AUTHOR_READY, unread).valid()).isTrue();
    }

    @Test
    void aPrerequisiteCommitMustBeUpstreamWithTheBugIdInTheSubject() {
        ResultContext triage = new ResultContext(JobKind.TRIAGE, "JDK-8212345", Optional.empty(), OptionalInt.empty(), UPSTREAM);
        String good = edit(TRIAGE_ACCEPT, n -> n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001").put("commit", SHA2));
        String wrongSubject = edit(TRIAGE_ACCEPT, n -> n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001").put("commit", SHA));
        String notUpstream = edit(TRIAGE_ACCEPT, n -> n.putArray("prerequisites")
                .addObject()
                .put("bug_id", "JDK-8200001")
                .put("commit", "1".repeat(40)));
        String noCommit = edit(TRIAGE_ACCEPT, n -> n.putArray("prerequisites").addObject().put("bug_id", "JDK-8200001"));

        assertThat(ResultChecker.check(good, triage).valid()).isTrue();
        assertThat(ResultChecker.check(wrongSubject, triage).problems())
                .containsExactly("prerequisite JDK-8200001: the subject of " + SHA + " does not start with the bug id");
        assertThat(ResultChecker.check(notUpstream, triage).problems())
                .containsExactly("prerequisite JDK-8200001: commit " + "1".repeat(40) + " is not upstream");
        // without a commit the daemon falls back to git log --grep (5.3.1): not a validation problem
        assertThat(ResultChecker.check(noCommit, triage).valid()).isTrue();
    }

    @Test
    void ciUnrelatedNeedsARetriggerLeft() {
        ResultContext withLeft = new ResultContext(JobKind.FIX, "JDK-8212345", Optional.empty(), OptionalInt.of(1), UPSTREAM);
        ResultContext none = new ResultContext(JobKind.FIX, "JDK-8212345", Optional.empty(), OptionalInt.of(0), UPSTREAM);
        ResultContext unknown = new ResultContext(JobKind.FIX, "JDK-8212345", Optional.empty(), OptionalInt.empty(), UPSTREAM);

        assertThat(ResultChecker.check(FIX_CI_UNRELATED, withLeft).valid()).isTrue();
        assertThat(ResultChecker.check(FIX_CI_UNRELATED, none).problems())
                .containsExactly("CI_UNRELATED is not available: no CI retrigger left");
        assertThat(ResultChecker.check(FIX_CI_UNRELATED, unknown).valid()).isFalse();
    }

    @Test
    void severalProblemsAreAllReported() {
        ResultContext wrong = new ResultContext(JobKind.FIX, "JDK-8000001", Optional.of(SHA2), OptionalInt.of(0), UPSTREAM);

        assertThat(ResultChecker.check(AUTHOR_READY, wrong).problems()).hasSize(3);
    }
}
