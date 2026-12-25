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
   umask 077                              # so that what a jchaosctl you start by hand creates is private (section 5)
   alias jchaosctl='java -Duser.timezone=UTC -jar "$JCHAOS_HOME/app/quarkus-run.jar"'
   ```
4. **Bob Shell install and API key.** Place the Bob Shell install in `jchaos/bobshell/` (containing `bin/bob`, or exactly one directory such as `bob-2.1.0/bin/bob`; untracked, never committed). Obtain an Inference-scope `BOB_API_KEY` (no `--team-id` needed).
5. **Container registry.** `registry.access.redhat.com` is used by default (no login required). To use the authenticated Red Hat registry instead, set `BASE_IMAGE=registry.redhat.io/...` and run `podman login registry.redhat.io`.
6. **GitHub credentials and repository configuration.** Choose one mode (`jchaos.github.auth`, default `pat`):
   * **PAT:** a fine-grained `GITHUB_API_KEY` scoped to the target repository only (e.g. `jiekang/jchaos`) with read/write permissions for Contents, Pull requests, Issues, and Actions.
   * **GitHub App:** an App installed on the target repository only, with a client ID and a private key file. Follow [GitHub App mode](#github-app-mode) (it replaces `GITHUB_API_KEY`).

   Target repository rulesets and branch protection must be configured as described in [section 10.2](architecture/configuration-and-operations.md#102-deployment) (in App mode, with the App as a bypass actor).
7. Check the host: `podman info >/dev/null && echo ok`.

## 2. The daemon files

Check out the `jchaos` branch (not `master`), then, from the `jchaos/` directory of the checkout:

```
(cd daemon && ./mvnw -B -ntp package -DskipTests)               # the fast-jar is daemon/target/quarkus-app/
install -d -m 0700 "$JCHAOS_HOME/app" && cp -a daemon/target/quarkus-app/. "$JCHAOS_HOME/app/"
```

**Secrets file.** Mode 0600, read only by systemd (`EnvironmentFile=`). Placeholders. PAT mode, two keys:

```
install -d -m 0700 ~/.config/jchaos
install -m 0600 /dev/null ~/.config/jchaos/jchaos.env
cat >> ~/.config/jchaos/jchaos.env <<'EOF'
GITHUB_API_KEY=<fine-grained token for jiekang/jchaos only>
BOB_API_KEY=<Bob Inference-scope API key>
EOF
```

GitHub App mode (after [GitHub App mode](#github-app-mode)), `GITHUB_API_KEY` is replaced by the App variables:

```
install -d -m 0700 ~/.config/jchaos
install -m 0600 /dev/null ~/.config/jchaos/jchaos.env
cat >> ~/.config/jchaos/jchaos.env <<'EOF'
GITHUB_APP_CLIENT_ID=<client ID of the App>
GITHUB_APP_PRIVATE_KEY_FILE=/var/jchaos/.config/jchaos/github-app.pem
# GITHUB_APP_INSTALLATION_ID=<numeric installation id; optional, discovered when absent>
BOB_API_KEY=<Bob Inference-scope API key>
EOF
```

Put the real values in with an editor instead, so that they stay out of the shell history.

**`$JCHAOS_HOME/jchaos.properties`.** The only required key is the agent image tag. The defaults of the network and the
proxy are the ones used below, so they need no line:

```
jchaos.image.tag=<tag printed by scripts/build-agent-image.sh, for example 2.1.0-20261204.1>
# jchaos.github.auth=pat                      (default; set to app for GitHub App mode, see GitHub App mode)
# jchaos.mode=stage                           (default; promote only as described in Stage-mode acceptance)
# jchaos.network.name=jchaos-agents           (default)
# jchaos.proxy.url=http://jchaos-proxy:3128   (default: the container name of the proxy on that network)
# jchaos.proxy.allowed-hosts=...              (default list; see section 6 to change it)
```

Build the agent image first: `scripts/build-agent-image.sh` (operator inputs in
[`architecture/agent-containers.md` 7.2.3](architecture/agent-containers.md#723-implementation-notes-and-deviations-real-image)).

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
`systemctl --user reset-failed jchaosd.service && systemctl --user start jchaosd.service`. For a temporary smoke test
where you do not want the daemon to start on boot, use `systemctl --user start jchaosd.service` instead of
`enable --now`. The first start runs the first scan (which also clones the mirror if it does not exist yet). The daemon
starts in `stage` mode.

## 5. Check it

```
set -a; . ~/.config/jchaos/jchaos.env; set +a        # the doctor also checks the credentials
jchaosctl doctor                                     # exit status 1 on any [FAIL]
jchaosctl status
```

`jchaosctl` writes the application log lines of its own start and stop (`started in`, `Profile prod activated`,
`Installed features`) to stderr; stdout carries only the command output. In a script, use `jchaosctl status 2>/dev/null`.
An interactive shell alias is not visible inside a script, so a script must define `jchaosctl` as a function:
`jchaosctl() { java -Duser.timezone=UTC -jar "$JCHAOS_HOME/app/quarkus-run.jar" "$@"; }`.

The `file permissions` line must read `[PASS] owner only`. The service itself runs with `UMask=0077`, but a `jchaosctl`
you start by hand uses the umask of your shell, and Quarkus then creates `$JCHAOS_HOME/logs` (and the log file in it)
readable by the group and others, so that the check fails with `group or others can access: logs`. Run
`umask 077` in the shell first (section 1), and fix an existing directory with `chmod 0700 "$JCHAOS_HOME/logs"`. `logs/`
is the only directory that needs a permission fix.

**Do not run `chmod -R` on `$JCHAOS_HOME`** (for example `chmod -R go-rwx`). It is the home directory of the service
account, so the account's rootless Podman storage (`$JCHAOS_HOME/.local/share/containers`) is under it; a recursive
change of its modes breaks that storage, and the doctor's `egress proxy` check then fails until `podman system reset`
and a reload of the images.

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
* Routing of `bob run` to `api.us-east.bob.ibm.com` through the proxy is verified with the real agent image, and all stage and production jobs ran with the default host list. Whether
  Bob's telemetry (gRPC), MCP and update-check traffic honours `HTTPS_PROXY`, and whether it needs further hosts, is not
  verified. The proxy denies every other host, and a blocked call did not fail a job. `DENY <host>` lines in the proxy
  log (`podman logs jchaos-proxy`) name the hosts that were refused.

## 9. First scheduled release

`release.sh` compares the quoted version on the first line of `java -version` (a suffix after the first `-` or `+` is
dropped) with the scheduled version, and the version-bump PR assumes that only `DEFAULT_VERSION_UPDATE` and
`DEFAULT_VERSION_DATE` change in `make/autoconf/version-numbers` between releases. Both were checked on a test tree
(`11.0.33-internal` passes, a wrong version gives `VERSION_MISMATCH`), not on the real seeded tree. **The first scheduled
release (11.0.34, 2027-01-19) is the first real check of both.** Read `release.log` of the release job
(`jobs/<job_id>/release.log` in `$JCHAOS_HOME`; its first line is `RESULT: PASS` or `RESULT: FAIL <reason code>`):

* `VERSION_MISMATCH`: the line `version-numbers: DEFAULT_VERSION_UPDATE=... DEFAULT_VERSION_DATE=...` shows what the
  script read from the release branch head. Compare it with the schedule entry. If the tree needs other fields to change
  as well, the version-bump commit of [section 5.4.2](architecture/jobs-and-scheduling.md#542-version-bump) is not
  enough.
* `JAVA_VERSION_MISMATCH`: the first line of `java -version` is in `release.log` and the failure line reads
  `java reports '<x>', expected <y>`. If the format differs from `openjdk version "11.0.34" 2027-01-19`, change the
  parsing in `scripts/release.sh`.

Recover as in [section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging) (`jchaosctl release-verify`).

## 10. Rotate keys

The daemon reads `GITHUB_API_KEY` (or the GitHub App key file) and `BOB_API_KEY` only at startup. An expired Bob key shows as `bob_unavailable` events
and raises an alert after three consecutive occurrences; an expired GitHub token shows as HTTP 401 in the watch cycle.
To rotate either key:

1. Write the new key into `~/.config/jchaos/jchaos.env`. For the GitHub App key, generate a new private key in the App settings and replace `~/.config/jchaos/github-app.pem` (mode 0600) instead.
2. Restart the daemon: `systemctl --user restart jchaosd.service`.
3. Reload the environment file in your shell (`set -a; . ~/.config/jchaos/jchaos.env; set +a`) and run `jchaosctl doctor`.
4. For the GitHub App key, delete the old private key in the App settings. There is no hot reload.

## GitHub App mode

Optional alternative to the fine-grained `GITHUB_API_KEY`. The daemon then acts as `<slug>[bot]` and its commits carry
that identity ([security model](architecture/security-model.md#11-security-model),
[git identity](architecture/workspaces-and-git.md#9-workspaces-and-git-handling)).

1. **Create the App** under the repository owner's account (GitHub, Settings, Developer settings, GitHub Apps, New). Disable
   webhooks (no URL, no events). Repository permissions only: Contents read/write, Pull requests read/write, Issues
   read/write, Actions read/write, Metadata read. No `Workflows`, no `Administration`, and no organization or account
   permissions (`doctor` fails on any extra one). "Where can this GitHub App be installed": only on this account.
2. **Install it** on the target repository only (`Only select repositories` = `jiekang/jchaos`). Note the **client ID**
   from the App's settings page and, optionally, the installation id (the last path segment of the installation URL; the
   daemon discovers it when it is absent).
3. **Generate a private key** on the App's settings page (a `.pem` file is downloaded) and store it with mode 0600:
   ```
   install -m 0600 ~/Downloads/<app>.<date>.private-key.pem ~/.config/jchaos/github-app.pem
   ```
4. **Configure.** Keep `BOB_API_KEY` in `~/.config/jchaos/jchaos.env` and add `GITHUB_APP_CLIENT_ID`,
   `GITHUB_APP_PRIVATE_KEY_FILE` and optionally `GITHUB_APP_INSTALLATION_ID` (sample in section 2). A leftover
   `GITHUB_API_KEY` is ignored with a startup warning, so it can stay for a rollback. In
   `$JCHAOS_HOME/jchaos.properties` set `jchaos.github.auth=app`.
5. **Agent image.** Build the agent image from a checkout that includes the `git_identity` support
   (`scripts/build-agent-image.sh`) and set the new `jchaos.image.tag`. In App mode an older image fails every harvest
   with `BAD_IDENTITY`.
6. **Rulesets.** Add the App as a **bypass actor** (`always`) on the `master`, `release/*` and tag rulesets, next to
   Repository Admin. `doctor` cannot check rulesets.
7. **Check.** `jchaosctl doctor` shows `credentials`, `github app`, `clock skew` and `labels` as passing. `github app` mints
   an installation token and fails if the installation is on all repositories or has a missing or prohibited permission.
8. **Start in `stage` mode** (`jchaos.mode=stage`) and restart the service. Promote as described in Stage-mode acceptance.

**Roll back to PAT.** Stop the service, set `jchaos.github.auth=pat` (or remove the line), make sure `GITHUB_API_KEY` is in
`jchaos.env`, and start. No state migration is needed. A job that started in App mode and ends after the rollback is still
verified against the identity recorded for it.

## Stage-mode acceptance

Run by the operator with a real `BOB_API_KEY` and real GitHub credentials (a `GITHUB_API_KEY` that is fine-grained and scoped to the target repository only, or the App of [GitHub App mode](#github-app-mode)), `jchaos.mode=stage`, and a small `scan.since` (for example 3 days) so the first scan is small.

1. **Doctor and service setup.** `jchaosctl doctor` passes: Podman, agent image, sizing, disk, token scopes, clock, and egress proxy. The systemd user unit `jchaosd.service` is configured with `SuccessExitStatus=143`, `UMask=0077`, user lingering enabled (`loginctl enable-linger jchaos`), and starts cleanly (`systemctl --user status jchaosd`).
2. **First scan and issue pacing.** The daemon's first start runs the first scan (a later `scan-now` is not the first scan). The `[jchaos] Control` issue exists from startup. Candidate issues are created first at the 5-second pacing, and the `[jchaos] Daily scan` issue appears after them (about 5 seconds per new candidate, not within a minute). Each candidate has a `triage` job scheduled.
3. **Triage completion and Bob outages.** Wait for all triage jobs to end. Every candidate triage job ends with a verdict (`ACCEPT` as `staged`, or `EXCLUDE` as `excluded`), a `security` flag, and a rationale in its issue, except during a Bob outage (a `BOB_UNAVAILABLE` job keeps its attempt and pauses dispatching for 15 minutes, so it can stay `discovered` longer than 3 times the triage timeout). No candidate is stuck `queued` or `triaging` indefinitely.
4. **Verdict reading and resource caps.** Read at least 10 verdicts against the actual commits. Check that `ACCEPT` and `EXCLUDE` are plausible for JDK 11, and that obviously security-relevant commits are flagged. Verify Bob turns and costs in `bob.jsonl` against the defaults (`bob.max-cost.triage=5`, `bob.max-turns.triage=60`); actual cost is about 0.5 Bobcoins per triage job.
5. **Crash recovery.** Kill the daemon (`kill -9`) during a triage job and restart it. systemd restarts after 10 s. The recovery pass can take about 90 s with a running container; the container survives, is reattached and its result harvested, no `daemon_stopped` event is emitted, the lock file is taken over cleanly, and there is no duplicate issue created.
6. **Pause and resume.** Run `jchaosctl pause`, then `jchaosctl resume`. `jchaosctl status` shows `paused (PAUSE file)` because the CLI also writes the `PAUSE` file. No new triage job starts while paused, and any running job finishes. The `jchaos-paused` label appears on the control issue and disappears within about one watch cycle after resume.
7. **Stage mode safety.** Check the `events` table: `stage_blocked` is zero, and the GitHub audit shows no push, PR, ref, or tag created by the token.
8. **Daily report and credential masking.** Check the daily report issue comment (posted for the previous UTC day, on that day's `[jchaos] Daily scan` issue, or on its own issue when that day has no scan issue, by the first pass after 00:00 UTC) and verify that no log contains either secret key.
9. **Stage findings.** Verify that all open items settled by stage mode (Bob error signatures, Bob caps, triage worktree cost, issue-creation rate limits) match the architecture documentation.
10. **Promotion to production.** Promotion to production (`jchaos.mode=production`) is allowed only after all preceding steps pass and the production-only prerequisites of [section 10.2](architecture/configuration-and-operations.md#102-deployment) are met (repository settings, content of `master`, CI gate checks).
