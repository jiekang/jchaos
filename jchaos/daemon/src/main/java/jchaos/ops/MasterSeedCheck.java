package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;

/**
 * The {@code master} seed check of architecture 10.2: {@code make/autoconf/version-numbers} and
 * {@code .github/workflows/main.yml} exist on {@code master} and the version values parse. It needs the
 * {@code GitHubGateway} and the mirror (phases 2 and 3), so for now it only reports that it cannot run. It is a
 * separate bean so that the WP that can implement it replaces this class and nothing else.
 */
@ApplicationScoped
public class MasterSeedCheck implements DoctorCheck {

    @Override
    public String name() {
        return "master seed";
    }

    @Override
    public Result run() {
        return Result.skipped("not available before the GitHub gateway and the mirror exist");
    }
}
