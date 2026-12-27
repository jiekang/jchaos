package jchaos.store;

import java.sql.SQLException;

/** A function that may throw {@link SQLException}. */
@FunctionalInterface
interface SqlFunction<T, R> {

    R apply(T value) throws SQLException;
}
