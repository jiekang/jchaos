package jchaos.store;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

/**
 * A partial update of a row: the columns to set and the columns to clear (set to {@code NULL}). A column that is not
 * mentioned is left alone. Subclasses add typed fluent setters. The {@link StateStore} implementation turns
 * {@link #changes()} into an {@code UPDATE}, and sets {@code updated_at} itself where the table has one.
 *
 * @param <C> the enum naming the patchable columns of one table
 */
public abstract class ColumnPatch<C extends Enum<C>> {

    private final Map<C, Object> changes;

    ColumnPatch(Class<C> columns) {
        this.changes = new EnumMap<>(columns);
    }

    /** Sets {@code column} to {@code value}. */
    final void put(C column, Object value) {
        if (value == null) {
            throw new IllegalArgumentException("use clear(" + column + ") to set NULL");
        }
        changes.put(column, value);
    }

    /** Sets {@code column} to {@code NULL}. */
    final void clear(C column) {
        changes.put(column, NULL);
    }

    /**
     * The changes in column order. A value of {@link #NULL} means "set to NULL". Other values are the typed value
     * given to the setter ({@code String}, {@code Integer}, {@code Boolean}, {@code Instant}, or an enum).
     */
    public final Map<C, Object> changes() {
        return Collections.unmodifiableMap(changes);
    }

    public final boolean isEmpty() {
        return changes.isEmpty();
    }

    /** Marker for "set the column to NULL" in {@link #changes()}. */
    public static final Object NULL = new Object() {
        @Override
        public String toString() {
            return "NULL";
        }
    };
}
