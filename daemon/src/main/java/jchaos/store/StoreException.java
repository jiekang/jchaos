package jchaos.store;

/**
 * An unexpected failure of the state database (an {@link java.sql.SQLException}, a closed store, a lost connection).
 * Business outcomes such as "the compare-and-set did not match" are return values, never this exception. The message
 * carries no SQL parameter values.
 */
public class StoreException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StoreException(String message, Throwable cause) {
        super(message, cause);
    }

    public StoreException(String message) {
        super(message);
    }
}
