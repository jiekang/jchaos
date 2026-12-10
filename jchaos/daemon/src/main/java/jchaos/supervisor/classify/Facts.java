package jchaos.supervisor.classify;

import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import jchaos.model.JobKind;

/**
 * Everything {@link BobOutcomeClassifier} looks at. Every field except {@code kind}, {@code timedOut} and
 * {@code oomKilled} comes from files or streams that the agent can write, so none of it is trusted beyond what the
 * classifier does with it.
 *
 * @param kind                   the job kind
 * @param timedOut               whether the supervisor killed the container at the wall-clock timeout
 * @param oomKilled              {@code State.OOMKilled} of {@code podman inspect}
 * @param exitCode               the container's exit code; may be empty only if {@code timedOut}
 * @param result                 the state of {@code /workspace/job/result.json} (ignored for {@code release})
 * @param lastEvents             the last non-blank lines of {@code /workspace/job/bob.jsonl}, oldest first, as read (they may be
 *                               truncated or not JSON at all)
 * @param containerStderrTail    the tail of the container's own stderr ({@code podman logs}), not of {@code agent.log}
 */
public record Facts(
        JobKind kind,
        boolean timedOut,
        boolean oomKilled,
        OptionalInt exitCode,
        ResultState result,
        List<String> lastEvents,
        String containerStderrTail) {

    public Facts {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(exitCode, "exitCode");
        Objects.requireNonNull(result, "result");
        lastEvents = List.copyOf(lastEvents);
        containerStderrTail = containerStderrTail == null ? "" : containerStderrTail;
        if (exitCode.isEmpty() && !timedOut) {
            throw new IllegalArgumentException("a container that was not killed has an exit code");
        }
    }
}
