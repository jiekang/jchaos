package jchaos.github;

/**
 * A push named a ref the Gateway never writes: anything outside {@code backport/*}, {@code release-prep/*},
 * {@code release/*} and the release tags, in particular the base branch and {@code jchaos}, and any non-create or
 * non-fast-forward update (architecture 11).
 */
public class RefNotAllowedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public RefNotAllowedException(String ref) {
        super("ref not allowed: " + ref);
    }
}
