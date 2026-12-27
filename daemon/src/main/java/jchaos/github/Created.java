package jchaos.github;

/**
 * The result of an idempotent create: the object, and whether this call created it. {@code created} is false when the
 * object existed already (found by its marker, title or head ref) and was adopted.
 */
public record Created<T>(T value, boolean created) {}
