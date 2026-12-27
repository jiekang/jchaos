package jchaos.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import jchaos.config.EnvSecrets;
import jchaos.fakes.FakeExecutables;
import jchaos.fakes.TestConfig;
import jchaos.git.DefaultProcessRunner;
import jchaos.git.ProcessRunner;
import jchaos.podman.CliPodmanClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Podman, image and egress proxy checks against a fake {@code podman} script on a pinned {@code PATH}: no
 * Podman, no network. The real proxy is checked by {@code doctor} on a deployed host.
 */
class PodmanChecksTest {

    private static final String IMAGE = "jchaos-agent:test";

    @TempDir
    Path dir;

    private FakeExecutables fakes;
    private CliPodmanClient client;

    @BeforeEach
    void setUp() {
        fakes = FakeExecutables.in(dir);
        ProcessRunner runner = spec -> new DefaultProcessRunner(Clock.systemUTC()).run(fakes.pin(spec));
        client = new CliPodmanClient(runner, new EnvSecrets(Map.of()));
    }

    private void podman(String body) {
        fakes.script("podman", body);
    }

    private List<List<String>> podmanCalls() {
        return fakes.calls("podman").stream().map(FakeExecutables.Call::args).toList();
    }

    // ---- podman

    @Test
    void podmanCheckPassesWhenPodmanInfoSucceeds() {
        podman("exit 0");

        DoctorCheck.Result result = new PodmanCheck(client).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(podmanCalls()).containsExactly(List.of("info"));
    }

    @Test
    void podmanCheckFailsWhenPodmanInfoFailsOrPodmanIsNotInstalled() throws Exception {
        podman("echo 'Error: cannot' >&2\nexit 125");
        assertThat(new PodmanCheck(client).run().status()).isEqualTo(DoctorCheck.Status.FAIL);

        Files.delete(fakes.bin().resolve("podman"));
        assertThat(new PodmanCheck(client).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    // ---- image

    private ImageCheck imageCheck() {
        return new ImageCheck(client, TestConfig.of(dir));
    }

    private void imageWithLabels(String labelsJson) throws Exception {
        Files.writeString(dir.resolve("image.json"), "[{\"Config\":{\"Labels\":" + labelsJson + "}}]");
        podman("if [ \"$1 $2\" = 'image exists' ]; then exit 0; fi\ncat '" + dir.resolve("image.json") + "'");
    }

    @Test
    void imageCheckPassesWhenTheImageIsPresentWithItsBobVersionLabel() throws Exception {
        imageWithLabels("{\"jchaos.bob-version\":\"1.2.3\"}");

        DoctorCheck.Result result = imageCheck().run();

        assertThat(result).isEqualTo(DoctorCheck.Result.pass(IMAGE + ", Bob 1.2.3"));
        assertThat(podmanCalls()).containsExactly(List.of("image", "exists", IMAGE), List.of("image", "inspect", IMAGE));
    }

    @Test
    void imageCheckFailsWhenTheImageIsMissing() {
        podman("exit 1");

        DoctorCheck.Result result = imageCheck().run();

        assertThat(result).isEqualTo(DoctorCheck.Result.fail(IMAGE + " is not present"));
        assertThat(podmanCalls()).containsExactly(List.of("image", "exists", IMAGE));
    }

    @Test
    void imageCheckFailsWithoutTheBobVersionLabelOrWithABlankOne() throws Exception {
        imageWithLabels("{\"other\":\"x\"}");
        assertThat(imageCheck().run()).isEqualTo(DoctorCheck.Result.fail(IMAGE + " has no jchaos.bob-version label"));

        imageWithLabels("{\"jchaos.bob-version\":\"  \"}");
        assertThat(imageCheck().run().status()).isEqualTo(DoctorCheck.Status.FAIL);

        imageWithLabels("null");
        assertThat(imageCheck().run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void imageCheckFailsWhenPodmanCannotAnswer() {
        podman("echo 'Error: boom' >&2\nexit 125");

        assertThat(imageCheck().run()).isEqualTo(DoctorCheck.Result.fail("podman cannot inspect " + IMAGE));
    }

    // ---- egress proxy

    private EgressProxyCheck egressCheck(Map<String, String> overrides) {
        return new EgressProxyCheck(client, TestConfig.of(dir, overrides));
    }

    /** A fake podman: the network is {@code internal}; curl exits {@code deniedExit} for example.org, else {@code allowedExit}. */
    private void podmanForEgress(boolean internal, int allowedExit, int deniedExit) {
        podman("case \"$1\" in\n"
                + "  network) if [ \"$2\" = inspect ]; then echo '[{\"name\":\"jchaos-agents\",\"internal\":" + internal + "}]'; fi;;\n"
                + "  run) for last; do :; done\n"
                + "    case \"$last\" in\n"
                + "      https://example.org/) exit " + deniedExit + ";;\n"
                + "      *) exit " + allowedExit + ";;\n"
                + "    esac;;\n"
                + "esac");
    }

    private List<String> probedHosts() {
        return podmanCalls().stream()
                .filter(args -> args.get(0).equals("run"))
                .map(args -> args.get(args.size() - 1))
                .toList();
    }

    @Test
    void egressCheckPassesAndProbesEveryAllowedHostAndTheDeniedHost() {
        podmanForEgress(true, 0, 56);

        DoctorCheck.Result result = egressCheck(Map.of()).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(result.message()).contains("4 allowed host(s) probed").contains("1 wildcard skipped")
                .contains("example.org refused");
        assertThat(probedHosts()).containsExactly(
                "https://api.us-east.bob.ibm.com/", "https://example.org/",
                "https://login.ibm.com/", "https://example.org/",
                "https://myibm.ibm.com/", "https://example.org/",
                "https://bugs.openjdk.org/", "https://example.org/");
        assertThat(podmanCalls().get(0)).containsExactly("network", "inspect", "jchaos-agents");
        assertThat(podmanCalls().get(1))
                .contains("--network", "jchaos-agents", "HTTPS_PROXY=http://jchaos-proxy:3128", IMAGE);
    }

    @Test
    void egressCheckSkipsWildcardEntriesAndFailsWithoutAnExactHost() {
        podmanForEgress(true, 0, 56);

        DoctorCheck.Result result = egressCheck(Map.of("jchaos.proxy.allowed-hosts", "*.example.com,bugs.openjdk.org")).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.PASS);
        assertThat(probedHosts()).containsExactly("https://bugs.openjdk.org/", "https://example.org/");

        DoctorCheck.Result onlyWildcards = egressCheck(Map.of("jchaos.proxy.allowed-hosts", "*.example.com")).run();

        assertThat(onlyWildcards.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(onlyWildcards.message()).contains("no exact host");
    }

    @Test
    void egressCheckFailsWhenTheProxyLetsExampleOrgThrough() {
        podmanForEgress(true, 0, 0);

        assertThat(egressCheck(Map.of()).run())
                .isEqualTo(DoctorCheck.Result.fail("example.org was not refused by the proxy"));
    }

    @Test
    void egressCheckFailsWhenAnAllowedHostIsNotReachableAndNamesIt() {
        podmanForEgress(true, 56, 56);

        DoctorCheck.Result result = egressCheck(Map.of("jchaos.proxy.allowed-hosts", "bugs.openjdk.org")).run();

        assertThat(result).isEqualTo(DoctorCheck.Result.fail("bugs.openjdk.org is not reachable through the proxy"));
    }

    @Test
    void egressCheckFailsOnANetworkThatIsNotInternalAndStartsNoContainer() {
        podmanForEgress(false, 0, 0);

        DoctorCheck.Result result = egressCheck(Map.of()).run();

        assertThat(result).isEqualTo(DoctorCheck.Result.fail("network jchaos-agents is missing or not internal"));
        assertThat(probedHosts()).isEmpty();
    }

    @Test
    void egressCheckFailsWhenTheImageHasNoCurl() {
        podmanForEgress(true, 127, 127);

        assertThat(egressCheck(Map.of()).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }

    @Test
    void egressCheckFailsOnAProxyUrlThatIsNotWellFormedWithoutRunningPodman() {
        podmanForEgress(true, 0, 56);

        DoctorCheck.Result result = egressCheck(Map.of("jchaos.proxy.url", "http://user:pass@jchaos-proxy:3128")).run();

        assertThat(result.status()).isEqualTo(DoctorCheck.Status.FAIL);
        assertThat(result.message()).doesNotContain("pass");
        assertThat(fakes.calls("podman")).isEmpty();
    }

    @Test
    void egressCheckFailsWhenPodmanIsNotInstalled() throws Exception {
        podmanForEgress(true, 0, 56);
        Files.delete(fakes.bin().resolve("podman"));

        assertThat(egressCheck(Map.of()).run().status()).isEqualTo(DoctorCheck.Status.FAIL);
    }
}
