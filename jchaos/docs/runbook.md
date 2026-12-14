# jchaos operator runbook

How to install, start, check, change and stop the jchaos daemon and its egress proxy on one Linux host. The design is in
[`architecture/configuration-and-operations.md`](architecture/configuration-and-operations.md#102-deployment) and
[`architecture/agent-containers.md`](architecture/agent-containers.md#network-egress); this file is only the commands.
Commands marked **(root)** need root. Everything else runs as the service account, which is called `jchaos` below.
Placeholders are in `<angle brackets>`. Never write a real key into a file other than `jchaos.env`.

```mermaid
flowchart LR
  subgraph host["host (service account jchaos, rootless Podman)"]
    D["jchaosd.service<br/>(JVM, no listener)"]
    subgraph int["network jchaos-agents (--internal, 10.89.77.0/24): no route out"]
      A["agent container<br/>HTTPS_PROXY=http://jchaos-proxy:3128"]
      P["jchaos-proxy container<br/>10.89.77.2:3128"]
    end
    subgraph ext["network jchaos-egress (normal)"]
      P2["jchaos-proxy, second interface"]
    end
  end
  D -- podman run --> A
  A -- "CONNECT host:443" --> P
  P --- P2
  P2 -- "allowed hosts only, TLS end to end" --> Net((Internet))
```

The proxy container is attached to both networks. The agent containers are on the internal network only, so the proxy is
their only way out. No host port is published, and the proxy listens only on its address on the internal network.

## 1. Prerequisites (once per host)

1. **(root)** Rootless Podman 5.x, `git` 2.45.1 or later, and a JDK 25 (LTS) or newer at `/usr/bin/java`.
2. **(root)** The service account, with subuid and subgid ranges, and lingering so that its user manager starts at boot:
   ```
   useradd --create-home --home-dir /var/jchaos --shell /bin/bash jchaos
   grep '^jchaos:' /etc/subuid /etc/subgid          # both must list a range; if not:
   usermod --add-subuids 100000-165535 --add-subgids 100000-165535 jchaos
   loginctl enable-linger jchaos
   ```
3. Open a shell of the account that has its own user manager (`sudo -iu jchaos` alone has no `XDG_RUNTIME_DIR`):
   `machinectl shell jchaos@.host`. Everything below runs there. `JCHAOS_HOME` is the home directory, `/var/jchaos`:
   ```
   export JCHAOS_HOME=/var/jchaos
   chmod 0700 "$JCHAOS_HOME"
   alias jchaosctl='java -Duser.timezone=UTC -jar "$JCHAOS_HOME/app/quarkus-run.jar"'
   ```
4. Check the host: `podman info >/dev/null && echo ok`.

## 2. The daemon files

Check out the `jchaos` branch (not `master`), then, from the `jchaos/` directory of the checkout:

```
(cd daemon && ./mvnw -B -ntp package -DskipTests)               # the fast-jar is daemon/target/quarkus-app/
install -d -m 0700 "$JCHAOS_HOME/app" && cp -a daemon/target/quarkus-app/. "$JCHAOS_HOME/app/"
```

**Secrets file.** Two keys, mode 0600, read only by systemd (`EnvironmentFile=`). Placeholders:

```
install -d -m 0700 ~/.config/jchaos
install -m 0600 /dev/null ~/.config/jchaos/jchaos.env
cat >> ~/.config/jchaos/jchaos.env <<'EOF'
GITHUB_API_KEY=<fine-grained token for jiekang/jchaos only>
BOB_API_KEY=<Bob Inference-scope API key>
EOF
```

Put the real values in with an editor instead, so that they stay out of the shell history.

**`$JCHAOS_HOME/jchaos.properties`.** The only required key is the agent image tag. The defaults of the network and the
proxy are the ones used below, so they need no line:

```
jchaos.image.tag=<tag printed by scripts/build-agent-image.sh, for example 2.1.0-20261204.1>
# jchaos.mode=stage                           (default; promote only as in 13.8 of implementation.md)
# jchaos.network.name=jchaos-agents           (default)
# jchaos.proxy.url=http://jchaos-proxy:3128   (default: the container name of the proxy on that network)
# jchaos.proxy.allowed-hosts=...              (default list; see section 6 to change it)
```

Build the agent image first: `scripts/build-agent-image.sh` (operator inputs in
[`architecture/agent-containers.md` 7.2.3](architecture/agent-containers.md#723-implementation-notes-and-deviations-wp71-real-image)).

## 3. Network and proxy

From the `jchaos/` directory of the checkout:

```
# 3.1 The internal network (no route out) with a FIXED subnet, and a normal network for the proxy's route out
podman network create --internal --subnet 10.89.77.0/24 jchaos-agents
podman network create jchaos-egress

# 3.2 The proxy image and its allowlist
podman build -f proxy/Containerfile -t jchaos-proxy:1 proxy
install -m 0644 proxy/allowed-hosts.txt ~/.config/jchaos/allowed-hosts.txt

# 3.3 The proxy as a user service
install -d ~/.config/systemd/user
install -m 0644 systemd/jchaos-proxy.service systemd/jchaosd.service ~/.config/systemd/user/
systemctl --user daemon-reload
systemctl --user enable --now jchaos-proxy.service
systemctl --user status jchaos-proxy.service
journalctl --user -u jchaos-proxy.service -o cat | grep -E '^(LISTEN|ALLOW|DENY)'
```

* The build pulls `registry.access.redhat.com/ubi10/ubi-minimal@sha256:aebb7daf...` (no login required).
  To use `registry.redhat.io` instead: `--build-arg BASE_IMAGE=registry.redhat.io/ubi10/ubi-minimal@sha256:<digest>`
  after `podman login registry.redhat.io`.
* The subnet must be free (`podman network ls`, then `podman network inspect <name> | grep subnet`). If you pick another
  subnet, change the address `10.89.77.2` in **both** the `--network jchaos-agents:ip=` and `--listen` options of
  `jchaos-proxy.service`. A fixed address is how the proxy binds only to its internal interface.
* To use other names, change `network.name` / `proxy.url` in `jchaos.properties` and the units to match.
  `proxy.url` is `http://<container name of the proxy>:3128`; Podman's DNS on the internal network resolves the name.

## 4. Install and start the daemon

```
systemctl --user daemon-reload
systemctl --user enable --now jchaosd.service
systemctl --user status jchaosd.service
journalctl --user -u jchaosd.service -o cat | grep -v '^{' | tail -30    # lines that start with { are the application log
```

The unit pulls in `jchaos-proxy.service` (`Wants=`, `After=`). A start that fails a startup check (proxy not ready,
image missing, Podman broken) exits with status 1 and the name of the check. systemd retries every 10 s, at most 5 times
in 5 minutes, and then leaves the unit `failed`. Fix the cause, then
`systemctl --user reset-failed jchaosd.service && systemctl --user start jchaosd.service`. The daemon starts in `stage`
mode.

## 5. Check it

```
set -a; . ~/.config/jchaos/jchaos.env; set +a        # the doctor also checks the credentials
jchaosctl doctor                                     # exit status 1 on any [FAIL]
jchaosctl status
```

The `egress proxy` line must read `[PASS] ... allowed host(s) probed and reachable (N wildcard skipped) and example.org
refused on jchaos-agents`. Failures of that check:

| Message | Cause |
|---------|-------|
| `network <name> is missing or not internal` | create it with `podman network create --internal` (section 3.1); an existing network cannot be changed, so remove it (`podman network rm`) and create it again |
| `<host> is not reachable through the proxy` | proxy not running or not on `network.name`; `proxy.url` names another container; the host is not in `allowed-hosts.txt`; the host is not reachable from the proxy (DNS, firewall); the agent image has no `curl`. `podman logs jchaos-proxy` shows `ALLOW <host>` or `DENY <host> <reason>` |
| `example.org was not refused by the proxy` | `example.org` is in the allowlist, or the proxy is not an allowlist proxy |
| `podman cannot run the egress probes` | `podman` itself failed; run `podman info` |
| `proxy.allowed-hosts has no exact host to probe` | the list has only wildcard entries; add at least one exact host |

The check probes only the exact hosts of `proxy.allowed-hosts` (a wildcard is not a name `curl` can resolve). A wildcard
entry is confirmed only by a real Bob run.

## 6. Change the allowlist

```
$EDITOR ~/.config/jchaos/allowed-hosts.txt           # the proxy: one host or *.wildcard per line, port 443 only
$EDITOR "$JCHAOS_HOME/jchaos.properties"             # jchaos.proxy.allowed-hosts=<the same list, comma separated>
jchaosctl pause                                      # no new job starts; a running job may fail when the proxy restarts
systemctl --user restart jchaos-proxy.service
systemctl --user restart jchaosd.service             # the properties are read at startup
jchaosctl doctor
jchaosctl resume
```

A wildcard `*.example.com` matches any host below `example.com` (not `example.com` itself). The daemon refuses a bare
`*` and a top-level wildcard such as `*.com`; the proxy refuses those too, and also an IP address or an entry with a
port, and then does not start (the unit goes to `failed`; `journalctl --user -u jchaos-proxy.service` names the line).
Keep the two lists equal: the daemon never reads the proxy's file.

To rebuild the proxy image (new base digest, new version of `jchaos_proxy.py`): build it with a new tag, change the tag in
`~/.config/systemd/user/jchaos-proxy.service`, then `systemctl --user daemon-reload && systemctl --user restart jchaos-proxy.service`.

## 7. Stop and remove

```
systemctl --user stop jchaosd.service        # waits up to 11 minutes (TimeoutStopSec=660s) for the shutdown grace of 10 minutes
systemctl --user stop jchaos-proxy.service
systemctl --user disable jchaosd.service jchaos-proxy.service
# to remove what section 3 created (the daemon state in $JCHAOS_HOME is not touched):
podman network rm jchaos-agents jchaos-egress
podman rmi jchaos-proxy:1
```

`systemctl --user stop` is a clean stop: the JVM exits with status 143 on SIGTERM, which the unit accepts
(`SuccessExitStatus=143`). To pause work without stopping the daemon, use `jchaosctl pause` and `jchaosctl resume`.

## 8. Limits of this setup

* The proxy has no upstream-proxy support. A host that reaches the Internet only through a corporate proxy needs a
  change to `jchaos_proxy.py` (not done).
* The proxy refuses names that resolve to private, loopback, link-local or other non-global addresses (so an allowed name
  cannot be pointed at the host). An allowed host that resolves to a private address, for example an internal mirror, is
  therefore refused.
* Routing of `bob run` to `api.us-east.bob.ibm.com` through the proxy is verified with the real agent image. Whether
  Bob's telemetry, MCP and update-check traffic honours `HTTPS_PROXY`, and whether it needs further hosts, has not been
  verified: watch the proxy log during the stage run.
