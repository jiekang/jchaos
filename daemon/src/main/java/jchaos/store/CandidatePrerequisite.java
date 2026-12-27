package jchaos.store;

/**
 * A row of {@code candidate_prerequisites}: {@code bugId} stays {@code blocked} until {@code prerequisiteBugId} is
 * {@code merged} (architecture 5.3.1).
 *
 * @param bugId              the dependent candidate
 * @param prerequisiteBugId  the candidate that must be merged first, different from {@code bugId}
 * @param prerequisiteCommit the verified upstream commit of the prerequisite, 40 hex characters
 */
public record CandidatePrerequisite(String bugId, String prerequisiteBugId, String prerequisiteCommit) {}
