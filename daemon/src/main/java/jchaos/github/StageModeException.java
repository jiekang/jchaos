package jchaos.github;

/** Thrown for an operation of category {@link GatewayOperation.Category#CODE} in stage mode (architecture 3.5.4). */
public class StageModeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final GatewayOperation operation;

    public StageModeException(GatewayOperation operation) {
        super("refused in stage mode: " + operation);
        this.operation = operation;
    }

    public GatewayOperation operation() {
        return operation;
    }
}
