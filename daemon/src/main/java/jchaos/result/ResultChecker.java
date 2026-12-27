package jchaos.result;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Validates a {@code result.json} the way the daemon must before it acts on it: the schema first
 * ({@link JobContract#validateResult}), then the checks of architecture 14.3 that a schema cannot express:
 *
 * <ul>
 *   <li>{@code kind} and {@code bug_id} equal the job's;
 *   <li>for kinds with a worktree head check, {@code head_sha} (when present) equals the worktree {@code HEAD}; for {@code review} jobs, {@code head_sha} is optional in the agent result and the daemon injects the trusted launch head SHA into the stored result;
 *   <li>each {@code prerequisites[].commit} exists upstream and its subject starts with that bug's id (5.3.1);
 *   <li>{@code CI_UNRELATED} is accepted only while {@code ci_retriggers_left} was above 0.
 * </ul>
 *
 * <p>A rejected result is an invalid result (architecture 7.5: a workload failure that consumes the attempt). The
 * problems are for events and logs; they can quote untrusted text, so they are never posted to GitHub.
 */
public final class ResultChecker {

    /** The outcome of a check: the result when there is no problem, otherwise the problems. */
    public record Checked(Optional<JobResult> result, List<String> problems) {

        public Checked {
            problems = List.copyOf(problems);
        }

        public boolean valid() {
            return result.isPresent();
        }
    }

    private ResultChecker() {}

    public static Checked check(String json, ResultContext context) {
        List<String> schemaProblems = JobContract.validateResult(json);
        if (!schemaProblems.isEmpty()) {
            return new Checked(Optional.empty(), schemaProblems);
        }
        JobResult result = JobContract.parseResult(json);

        List<String> problems = new ArrayList<>();
        if (result.kind() != context.kind()) {
            problems.add("kind is " + result.kind().wire() + ", the job is " + context.kind().wire());
        }
        if (!result.bugId().equals(context.bugId())) {
            problems.add("bug_id does not match the job");
        }
        result.headSha().ifPresent(head -> context.worktreeHead().ifPresent(actual -> {
            if (!head.equals(actual)) {
                problems.add("head_sha is not the worktree HEAD");
            }
        }));
        for (JobResult.Prerequisite prerequisite : result.prerequisites()) {
            prerequisite.commit().ifPresent(commit -> checkPrerequisite(prerequisite.bugId(), commit, context, problems));
        }
        if (result.outcome() == Outcome.CI_UNRELATED && context.ciRetriggersLeft().orElse(0) <= 0) {
            problems.add("CI_UNRELATED is not available: no CI retrigger left");
        }
        return problems.isEmpty()
                ? new Checked(Optional.of(result), List.of())
                : new Checked(Optional.empty(), problems);
    }

    private static void checkPrerequisite(String bugId, String commit, ResultContext context, List<String> problems) {
        if (!context.upstream().isUpstream(commit)) {
            problems.add("prerequisite " + bugId + ": commit " + commit + " is not upstream");
            return;
        }
        Optional<String> subject = context.upstream().subject(commit);
        if (subject.isEmpty() || !subject.get().startsWith(bugId + ":")) {
            problems.add("prerequisite " + bugId + ": the subject of " + commit + " does not start with the bug id");
        }
    }
}
