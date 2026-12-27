package jchaos.github;

import java.util.Optional;

/**
 * The result of comparing two commits ({@code GET /compare/{base}...{head}}).
 *
 * @param status       how {@code head} stands to {@code base}: {@code ahead}, {@code behind}, {@code identical} or
 *                     {@code diverged}
 * @param mergeBaseSha the best common ancestor, absent if GitHub reports none
 */
public record Comparison(String status, Optional<String> mergeBaseSha) {}
