package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jchaos.podman.PodmanClient;

/** Rootless Podman works ({@code podman info}, architecture 10.2). Run by {@code doctor} and at startup. */
@ApplicationScoped
public class PodmanCheck implements DoctorCheck {

    private final PodmanClient podman;

    @Inject
    public PodmanCheck(PodmanClient podman) {
        this.podman = podman;
    }

    @Override
    public String name() {
        return "podman";
    }

    @Override
    public Result run() {
        return podman.podmanWorks() ? Result.pass("podman info succeeded") : Result.fail("podman info failed");
    }
}
