package jchaos.ops;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import jchaos.config.JchaosConfig;
import jchaos.git.ProcessException;
import jchaos.podman.EgressCheck;
import jchaos.podman.PodmanClient;

/**
 * The internal network {@code network.name} and the allowlist proxy (architecture 7.2 "Network egress", 10.2): every
 * exact host of {@code proxy.allowed-hosts} is reachable through the proxy and {@link #DENIED_HOST} is refused.
 * Wildcard entries ({@code *.example.com}) cannot be probed and are skipped; at least one exact host is required. Run
 * by {@code doctor} and at startup. Its unit tests use a fake {@code podman} executable; the real proxy is verified by {@code doctor} on a deployed host.
 */
@ApplicationScoped
public class EgressProxyCheck implements DoctorCheck {

    /** A host that is never in {@code proxy.allowed-hosts}: the proxy must refuse it. */
    public static final String DENIED_HOST = "example.org";

    private final PodmanClient podman;
    private final JchaosConfig config;

    @Inject
    public EgressProxyCheck(PodmanClient podman, JchaosConfig config) {
        this.podman = podman;
        this.config = config;
    }

    @Override
    public String name() {
        return "egress proxy";
    }

    @Override
    public Result run() {
        String image = PodmanClient.agentImage(config.image().tag());
        String network = config.network().name();
        List<String> allowedHosts = config.proxy().allowedHosts();
        if (allowedHosts.isEmpty()) {
            return Result.fail("proxy.allowed-hosts is empty");
        }
        List<String> exactHosts = allowedHosts.stream().filter(host -> !host.startsWith("*.")).toList();
        int wildcards = allowedHosts.size() - exactHosts.size();
        if (exactHosts.isEmpty()) {
            return Result.fail("proxy.allowed-hosts has no exact host to probe (wildcards are not probed)");
        }
        try {
            for (String host : exactHosts) {
                EgressCheck egress = podman.checkEgress(image, network, config.proxy().url(), host, DENIED_HOST);
                if (!egress.networkInternal()) {
                    return Result.fail("network " + network + " is missing or not internal");
                }
                if (!egress.allowedReachable()) {
                    return Result.fail(host + " is not reachable through the proxy");
                }
                if (!egress.deniedRefused()) {
                    return Result.fail(DENIED_HOST + " was not refused by the proxy");
                }
            }
        } catch (IllegalArgumentException e) {
            return Result.fail("the image, network, proxy URL or an allowed host is not well formed");
        } catch (ProcessException e) {
            return Result.fail("podman cannot run the egress probes");
        }
        return Result.pass(exactHosts.size() + " allowed host(s) probed and reachable (" + wildcards
                + " wildcard skipped) and " + DENIED_HOST + " refused on " + network);
    }
}
