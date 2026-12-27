# jchaos local runbook

Build jchaos and the agent image as your own user, hand them to the `jchaos` service account through `/tmp`, and run them
there as systemd user services. This is the short path for one machine. The full procedure (prerequisites, networks, checks,
allowlist changes, removal) is in [`runbook.md`](runbook.md); the section numbers below refer to it.

Two shells are used:

* **build shell**: your normal login, in the `jchaos/` directory of the checkout (the `jchaos` branch).
* **service shell**: `machinectl shell jchaos@.host`. It has its own user manager, so `systemctl --user` works. A plain
  `sudo -iu jchaos` does not.

Placeholders are in `<angle brackets>`. Never put a real key into the staging directory.

## 0. Before you start

The service account must already exist, with subuid/subgid ranges and lingering (runbook section 1, items 1 to 3), and
the service shell must have `JCHAOS_HOME=/var/jchaos` exported.

In the build shell you need Podman, a JDK 25 or newer for Maven, and the agent image inputs listed in
`scripts/build-agent-image.sh` (`docker/boot-jdk.tar.gz`, `docker/jtreg.zip`, `docker/ccache.tar.xz`, `bobshell/`).

## 1. Build (build shell)

```
# 1.1 The daemon (fast-jar in daemon/target/quarkus-app/)
(cd daemon && ./mvnw -B -ntp package -DskipTests)

# 1.2 The agent image. --check reports missing inputs without building.
scripts/build-agent-image.sh --check
scripts/build-agent-image.sh
```

The last line of the script prints the tag, `jchaos-agent:<tag>`. Keep it:

```
export AGENT_TAG=<tag printed by build-agent-image.sh, for example 2.1.0-20261210.1>
podman image exists localhost/jchaos-agent:$AGENT_TAG && echo ok
```

```
# 1.3 The proxy image (runbook section 3.2)
podman build -f proxy/Containerfile -t jchaos-proxy:1 proxy
```

## 2. Stage in /tmp (build shell)

The service account cannot read your home directory, so everything goes into a world-readable directory in `/tmp`.
The steps below do not copy any secret.

```
S=$(mktemp -d /tmp/jchaos-stage.XXXXXX)
cp -a daemon/target/quarkus-app "$S/app"
cp -a proxy/allowed-hosts.txt systemd/jchaosd.service systemd/jchaos-proxy.service "$S/"
podman save -o "$S/agent.tar" localhost/jchaos-agent:$AGENT_TAG
podman save -o "$S/proxy.tar" localhost/jchaos-proxy:1
chmod 755 "$S"; chmod -R a+rX "$S"
echo "$S"                                           # the path to use in section 3
```

`/tmp` is readable by every local user: do not copy `jchaos.env` or any other secret into `$S`. Delete `$S` when
section 4 is done (section 6).

## 3. Install (service shell)

```
machinectl shell jchaos@.host
export JCHAOS_HOME=/var/jchaos
export S=<the path printed in section 2>
export AGENT_TAG=<the same tag>
```

```
# 3.1 Images go into the account's own rootless Podman store
podman load -i "$S/agent.tar"
podman load -i "$S/proxy.tar"
podman images | grep -E 'jchaos-(agent|proxy)'

# 3.2 The daemon files
install -d -m 0700 "$JCHAOS_HOME/app"
cp -a "$S/app/." "$JCHAOS_HOME/app/"

# 3.3 The proxy allowlist and the two user units
install -d -m 0700 ~/.config/jchaos
install -m 0644 "$S/allowed-hosts.txt" ~/.config/jchaos/allowed-hosts.txt
install -d ~/.config/systemd/user
install -m 0644 "$S/jchaosd.service" "$S/jchaos-proxy.service" ~/.config/systemd/user/

# 3.4 The two networks, once (runbook section 3.1)
podman network create --internal --subnet 10.89.77.0/24 jchaos-agents
podman network create jchaos-egress
```

**Configuration, once.** Type the real values in an editor so they stay out of the shell history (runbook section 2):

```
install -m 0600 /dev/null ~/.config/jchaos/jchaos.env
$EDITOR ~/.config/jchaos/jchaos.env                 # GITHUB_API_KEY=<...>  and  BOB_API_KEY=<...>

echo "jchaos.image.tag=$AGENT_TAG" >> "$JCHAOS_HOME/jchaos.properties"
```

On a later update, only change the `jchaos.image.tag` line. The daemon reads the file at startup.

**GitHub App variant.** To run as a GitHub App instead of a PAT, create and install the App as in runbook
[GitHub App mode](runbook.md#github-app-mode), then put these in the editor in place of `GITHUB_API_KEY`:
`GITHUB_APP_CLIENT_ID=<...>` and `GITHUB_APP_PRIVATE_KEY_FILE=/var/jchaos/.config/jchaos/github-app.pem` (optionally
`GITHUB_APP_INSTALLATION_ID=<...>`), install the downloaded key with `install -m 0600`, and add
`jchaos.github.auth=app` to `$JCHAOS_HOME/jchaos.properties`. The agent image must be built from a checkout that has the
`git_identity` support (step 1.2 does that). To try the mode without a real App, the unit tests generate their own RSA
keys and a WireMock stand-in for GitHub ([development guide](development.md#4-test-strategy)). A hand-made key
(`openssl genrsa -traditional -out key.pem 2048; chmod 0600 key.pem`) only passes the key file checks: GitHub does
not know it, so minting a token and the `github app` check of `doctor` fail.

## 4. Run with systemctl (service shell)

```
systemctl --user daemon-reload
systemctl --user enable --now jchaos-proxy.service
systemctl --user status jchaos-proxy.service
systemctl --user enable --now jchaosd.service       # pulls in the proxy as well
systemctl --user status jchaosd.service
journalctl --user -u jchaosd.service -o cat | grep -v '^{' | tail -30
```

Then check it (runbook section 5):

```
alias jchaosctl='java -Duser.timezone=UTC -jar "$JCHAOS_HOME/app/quarkus-run.jar"'
set -a; . ~/.config/jchaos/jchaos.env; set +a
jchaosctl doctor
jchaosctl status
```

## 5. Update a running install

Repeat section 1 (a new image gets a new tag, so set `AGENT_TAG` again) and section 2, then in the service shell:

```
podman load -i "$S/agent.tar"
rm -rf "$JCHAOS_HOME/app" && install -d -m 0700 "$JCHAOS_HOME/app" && cp -a "$S/app/." "$JCHAOS_HOME/app/"
$EDITOR "$JCHAOS_HOME/jchaos.properties"            # set jchaos.image.tag=$AGENT_TAG
jchaosctl pause
systemctl --user restart jchaosd.service            # waits for the shutdown grace of up to 11 minutes
jchaosctl doctor && jchaosctl resume
```

Reload the units only if their files changed: copy them as in 3.3, then `systemctl --user daemon-reload` and restart.

## 6. Clean up

```
rm -rf "$S"                                         # service shell or build shell; the staging directory is only a courier
```

To stop and remove the services and networks, see runbook section 7.
