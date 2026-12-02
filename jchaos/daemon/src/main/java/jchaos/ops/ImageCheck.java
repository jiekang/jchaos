package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import jchaos.config.JchaosConfig;
import jchaos.git.ProcessException;
import jchaos.podman.PodmanClient;

/**
 * The agent image {@code jchaos-agent:<image.tag>} is present locally and carries its Bob version label
 * {@code jchaos.bob-version} (architecture 7.1, 10.2). Run by {@code doctor} and at startup.
 */
@ApplicationScoped
public class ImageCheck implements DoctorCheck {

    private final PodmanClient podman;
    private final JchaosConfig config;

    @Inject
    public ImageCheck(PodmanClient podman, JchaosConfig config) {
        this.podman = podman;
        this.config = config;
    }

    @Override
    public String name() {
        return "image";
    }

    @Override
    public Result run() {
        String image = PodmanClient.agentImage(config.image().tag());
        try {
            if (!podman.imageExists(image)) {
                return Result.fail(image + " is not present");
            }
            Optional<String> bobVersion = podman.imageLabel(image, PodmanClient.LABEL_BOB_VERSION);
            if (bobVersion.isEmpty() || bobVersion.get().isBlank()) {
                return Result.fail(image + " has no " + PodmanClient.LABEL_BOB_VERSION + " label");
            }
            return Result.pass(image + ", Bob " + bobVersion.get());
        } catch (ProcessException e) {
            return Result.fail("podman cannot inspect " + image);
        }
    }
}
