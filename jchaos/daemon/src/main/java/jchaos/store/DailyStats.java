package jchaos.store;

import java.time.LocalDate;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * A row of {@code daily_stats}. Reporting only: there are no caps (architecture 4.5).
 *
 * @param day         the local date
 * @param jobsStarted jobs started that day
 * @param tokensUsed  tokens, if Bob reported them
 * @param costUsed    Bobcoins, if reported
 * @param turnsUsed   turns, if reported
 */
public record DailyStats(
        LocalDate day, int jobsStarted, OptionalLong tokensUsed, OptionalDouble costUsed, OptionalInt turnsUsed) {}
