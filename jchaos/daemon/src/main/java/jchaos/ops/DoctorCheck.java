package jchaos.ops;

/**
 * One check of {@code jchaosctl doctor} (architecture 10.2). The daemon runs the same checks at startup. Checks are CDI
 * beans, so each work package adds its own (Podman, proxy and network, labels, the {@code master} seed) without
 * touching the command.
 */
public interface DoctorCheck {

    /** A short name, for example {@code database integrity}. */
    String name();

    Result run();

    enum Status {
        PASS,
        FAIL,
        /** The check cannot run yet, or does not apply in this mode. Not a failure. */
        SKIPPED
    }

    /** The message is shown to the operator: it must not contain a secret. */
    record Result(Status status, String message) {
        public static Result pass(String message) {
            return new Result(Status.PASS, message);
        }

        public static Result fail(String message) {
            return new Result(Status.FAIL, message);
        }

        public static Result skipped(String message) {
            return new Result(Status.SKIPPED, message);
        }
    }
}
