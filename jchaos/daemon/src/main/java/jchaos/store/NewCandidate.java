package jchaos.store;

/**
 * A candidate to insert. The row starts as {@code discovered}, with {@code created_at} and {@code updated_at} taken
 * from the store's clock. Whether a {@code candidate_created} event is also written is the caller's decision, in the
 * same {@link StateStore#write transaction}.
 *
 * @param bugId          {@code JDK-<7 or more digits>}
 * @param title          the upstream commit subject
 * @param upstreamCommit full 40-character SHA of the upstream commit
 */
public record NewCandidate(String bugId, String title, String upstreamCommit) {}
