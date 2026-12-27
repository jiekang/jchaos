[← Architecture overview](../architecture.md)

# 10. Configuration and Operations

## 10.1 `jchaos.properties` (defaults)

`$JCHAOS_HOME/jchaos.properties` is a standard Quarkus/SmallRye Config source (see [section 3.1](daemon-design.md#31-process-model)).
All application keys are under the `jchaos.` prefix and are bound to a typed `@ConfigMapping`. Any key can be overridden
by a system property or an environment variable (for example `JCHAOS_LIMITS_MAX_CONTAINERS`), and a missing or invalid
value fails startup. Besides each key's own format, startup also fails when `limits.max-triage-containers` is larger
than `limits.max-containers`, when `limits.ccache-gb` or `limits.min-free-gb` is below 1, when `ci.workflow`
contains a `/`, when `proxy.url` is not an http(s) URL or carries credentials (userinfo), or when a
`proxy.allowed-hosts` entry is not a host name. A wildcard entry is accepted only as `*.` followed by at least two labels
(`*.example.com`). A bare `*` or a top-level wildcard such as `*.com` is rejected.
Durations use the `60s` / `5m` / `4h` form. The Quarkus settings that the design depends on
(`quarkus.scheduler.start-mode=halted`) are fixed in the packaged `application.properties` and are not operator
settings. No HTTP extension is on the classpath, so the daemon has no listener (a boot test guards this), and
`quarkus.http.host-enabled` is not set.

| Key (prefix `jchaos.`) | Default | Meaning |
|-----------------------|---------|---------|
| `mode` | `stage` | Operating mode, `stage` or `production`. In `stage` the daemon only ingests and triages, and holds accepted candidates as `staged` for human review. It starts no `author`, `review`, `fix`, `ci-assess`, or `release` job and performs no push, PR, review, merge, or tag ([section 3.5](daemon-design.md#35-operating-modes)). Read at startup only |
| `github.auth` | `pat` | How the daemon authenticates to GitHub, `pat` or `app`. `pat` uses the fine-grained token in `GITHUB_API_KEY`. `app` uses a GitHub App installed on `repo.slug`, with `GITHUB_APP_CLIENT_ID`, `GITHUB_APP_PRIVATE_KEY_FILE` and optionally `GITHUB_APP_INSTALLATION_ID` from the environment file ([section 10.2](#102-deployment)). The mode decides which variables are required, and variables of the other mode are ignored with a startup warning. In `app` mode commits carry the `<slug>[bot]` identity and the agent image must be built with that support ([section 9](workspaces-and-git.md)). Read at startup only |
| `scan.cron` | `0 0 2 * * ?` | Daily scan time, a Quartz-style cron expression in UTC (02:00) |
| `scan.since` | 30 days before the first run | First-scan start date for `openjdk/jdk` commits and the earliest release schedule date considered. Fixed in `sync_state` at the first scan, so it does not move ([section 6](daily-scan.md)) |
| `release.schedule` | the 2027 table of [section 5.4.1](jobs-and-scheduling.md#541-release-schedule) | Comma-separated `<date>=<version>` entries (for example `2027-01-19=11.0.34,2027-02-16=11.0.35`), the dates being the third Tuesday of the month in UTC. The tag name is `jdk-<version>-ga`. Read at startup only. The operator adds the entries of each later year (the default covers 2027 only, and there is no warning when no future entry remains). A missing, malformed, or unsorted list fails startup, as does a version whose feature and interim components are not 11 and 0 |
| `release.version-bump-days` | `1` | Days before a scheduled release date when the daemon opens the version-bump PR ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)), which has top priority on the merge train |
| `watch.interval` | `60s` | Ledger watch period |
| `supervisor.interval` | `5s` | Supervisor tick |
| `limits.max-containers` | `3` | Concurrent agent containers |
| `limits.max-triage-containers` | `2` | At most this many of the containers may run `triage` jobs ([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)) |
| `limits.build-jobs` | cores / `max-containers` | `make JOBS` per container |
| `limits.memory-gb` | `9` | `--memory` per container (3 containers on a 32 GB host) |
| `limits.pids` | `4096` | `--pids-limit` per container |
| `limits.max-open-prs` | `15` | Open backport PR ceiling |
| `limits.max-attempts` | `3` | Attempts per job kind per candidate (derived from the `jobs` rows, [section 5.3](jobs-and-scheduling.md#53-dispatch-rules)) |
| `limits.max-fix-attempts` | `3` | Fix jobs per PR, including those ending in `CI_UNRELATED` (`ci-assess` jobs do not count) |
| `limits.max-ci-assessments` | `3` | `ci-assess` jobs per PR (T15). Past it, a failed test goes straight to T8 ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). Derived from the `jobs` rows |
| `limits.max-ci-retriggers` | `2` | CI retriggers per PR after a `CI_UNRELATED` fix result or an unavailable CI run (T14): a re-run of the failed jobs, or an empty commit if there is no completed run to re-run. Also the re-runs of the failed jobs of one release CI run ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). The daemon enforces it and passes the remainder to the `fix` job as `ci_retriggers_left` |
| `limits.max-prerequisite-depth` | `5` | Longest prerequisite chain of one candidate ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)). The daemon enforces it |
| `limits.ccache-gb` | `20` | Size cap for the shared ccache volume |
| `limits.min-free-gb` | `40` | Disk guard threshold |
| `policy.stale-pr-days` | `14` | Close PRs with no progress |
| `timeout.<kind>` | `triage` 15m, `ci-assess` 30m, `review` 60m, `fix` 60m, `author` 90m, `release` 120m | Wall-clock timeout of a container of each job kind ([section 7.2](agent-containers.md#72-container-contract)) |
| `retry.backoff` | `5m,30m,3h` | Comma-separated delays before retry 1, 2, 3, ... of a failed job. The last delay repeats ([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)) |
| `shutdown.grace` | `10m` | How long a graceful shutdown lets running containers finish before stopping them ([section 3.3](daemon-design.md#33-lifecycle-and-recovery)). `TimeoutStopSec` of the unit must be longer |
| `bob.outage-pause` | `15m` | Dispatcher pause after a Bob authentication or API outage error ([section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies)) |
| `retention.failed-worktree` | `3d` | How long the worktree, intake repository and job directory of a `FAILED` job are kept ([section 9](workspaces-and-git.md)) |
| `retention.job-logs` | `14d` | How long the job directory `jobs/<job_id>/` (logs, `result.json`, `inspect.json`) of a `SUCCEEDED` job is kept. The worktree and intake repository of a succeeded job are removed at once, and its `refs/jchaos/intake/<job_id>` ref in the mirror goes with the job directory ([section 9](workspaces-and-git.md)). It is also the backstop age for the daemon's `ci-evidence/` copies |
| `network.name` | `jchaos-agents` | Name of the internal Podman network that agent containers join ([section 7.2](agent-containers.md#network-egress)) |
| `proxy.url` | `http://jchaos-proxy:3128` | URL of the allowlist HTTPS proxy container, passed to agent containers as `HTTPS_PROXY` (not to `release`, which has no network). The proxy container is attached to `network.name` and to an external network, and the URL uses its container name on `network.name` |
| `proxy.allowed-hosts` | `*.us-east.bob.ibm.com`, `api.us-east.bob.ibm.com`, `login.ibm.com`, `myibm.ibm.com`, `bugs.openjdk.org` | Comma-separated hostnames the proxy must allow. The Bob hosts are the ones in IBM's firewall rules for Bob (`api.us-east.bob.ibm.com` is also the API address in the Bob Shell 2.1.0 source); routing of `bob run` to `api.us-east.bob.ibm.com` through the proxy is verified, whether the other hosts are needed is not. The daemon does not run the proxy. It uses the list for the `doctor` check, which probes only the exact hosts: a wildcard entry is for the proxy and is skipped ([section 7.2](agent-containers.md#network-egress)) |
| `repo.slug` | `jiekang/jchaos` | Target repository (`owner/name`) that the daemon works on: the `origin` of the mirror, and where issues, PRs, merges, and tags are created. The upstream `openjdk/jdk` is not configurable. Other documents name `jiekang/jchaos` as the default value |
| `repo.base-branch` | `master` | PR target, merge base, and the branch that release branches are cut from. Must not be `jchaos`, which holds only the jchaos system ([section 2.1](../architecture.md#21-branch-model)) |
| `repo.release-branch-prefix` | `release/` | Prefix of release branches (`<prefix><tag>-<short-sha>`), on which release tags are created ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)) |
| `repo.tag-prefix` | empty | Optional prefix for release tag names (default: `jdk-<version>-ga` unchanged) |
| `image.tag` | pinned | Agent image tag |
| `bob.max-turns.<kind>` | `triage` 60, `ci-assess` 80, `review` 150, `fix` 200, `author` 300 | `--max-turns` passed to `bob run` for each job kind. Initial values, to be tuned in stage mode (`review` now includes a build and test re-run) |
| `bob.max-cost.<kind>` | `triage` 5, `ci-assess` 8, `review` 20, `fix` 30, `author` 50 | `--max-cost` (Bobcoins) passed to `bob run` for each job kind. Initial values, to be tuned in stage mode. There is **no global or daily spend cap**: per-job caps and the concurrency cap are the only limits, and the daily report states the cost used |
| `ci.workflow` | `main.yml` | Existing OpenJDK workflow (`OpenJDK GHA Sanity Checks`) used as the build and test gate |
| `ci.timeout` | `240m` | Longest wait for a CI run on a head SHA to complete. For a PR, it is a CI fault handled by T14 (retrigger, then `CI_UNAVAILABLE`), and for a release branch it is `timed_out` and a verification failure. After a re-run of the failed jobs, the wait is counted from the re-run |
| `ci.waiver.enabled` | `true` | Whether the daemon launches `ci-assess` jobs (T15) and honours CI waivers ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). `false` restores the strict G4 with no agent involved. Read at startup only |
| `ci.waiver.min-confidence` | `HIGH` | Lowest `confidence` of a `ci-assess` result that can grant a waiver (`HIGH`, `MEDIUM`, or `LOW`). Anything below `HIGH` accepts more risk, and the daemon logs a warning at startup |
| `ci.waiver.max-failed-jobs` | `3` | A run with more failed test jobs than this gets no waiver (W4), because many failures are more likely a real regression or a systemic fault |
| `ci.history-runs` | `10` | How many recent completed runs of the workflow on other refs the daemon lists for each failed job name in `ci-history.json` |
| `ci.start-timeout` | `30m` | Longest wait after a push for a CI run to appear for the head SHA. Past it, the run counts as `not_started` (T14 for a PR, a verification failure for a release branch) |

## 10.2 Deployment

* **Build and deploy from the `jchaos` branch.** The `jchaosd` and `jchaosctl` fast-jar, `jchaos/docker/Dockerfile.agent`,
  `jchaos/skills/`, and `jchaos/scripts/` are built from the `jchaos` branch (not `master`, which holds only the JDK tree).
  The operator checks out `jchaos`, builds the app into `$JCHAOS_HOME/app/`, places the Bob Shell installation in
  the untracked `jchaos/bobshell/` folder, and builds the agent image with
  `jchaos/scripts/build-agent-image.sh` (which verifies inputs and sets `BOB_VERSION`; the build fails clearly if `jchaos/bobshell/` is missing,
  [section 7.1](agent-containers.md#71-image)). The daemon never updates its own code or the image. The skills, prompt
  templates, and scripts are baked into that image, so changing any of them means rebuilding the image, giving it a new
  tag, and setting `image.tag` in `jchaos.properties`.
* **GitHub credentials.** The mode is `jchaos.github.auth` in `$JCHAOS_HOME/jchaos.properties` (`pat` by default), and
  the secrets are in the systemd `EnvironmentFile`, never in `jchaos.properties`:
  * `pat`: `GITHUB_API_KEY`, a fine-grained token of the repository owner (`jiekang`) with Contents (read/write), Issues
    (read/write), Pull Requests (read/write), Actions (read/write), and Metadata (read-only) permissions
    ([section 11](security-model.md#11-security-model)).
  * `app`: a GitHub App installed on `repo.slug` only, with the same repository permissions and no `Workflows`,
    `Administration` or account permissions. The environment file holds `GITHUB_APP_CLIENT_ID` (the JWT issuer, found on
    the App's settings page), `GITHUB_APP_PRIVATE_KEY_FILE` (path of the downloaded private key, mode 0600, for example
    `%h/.config/jchaos/github-app.pem`, never mounted into a container) and optionally `GITHUB_APP_INSTALLATION_ID`
    (numeric, discovered once from `GET /repos/{slug}/installation` when absent). `GITHUB_API_KEY` may stay in the file
    for a rollback and is ignored with a warning. `BOB_API_KEY` is required in both modes. Rotating the key means
    replacing the file and restarting the service.
* **Repository settings.** In PAT mode the daemon uses the repository owner's account (`jiekang`), and in App mode the
  App (`<slug>[bot]`) ([section 11](security-model.md#11-security-model)). Enable **squash merge** (`squashMergeAllowed`)
  on the repository. Configure three rulesets: `master` branch protection (no force pushes, no branch deletion, and no
  required approving review), a `release/*` branch ruleset (updates, force pushes, and deletion blocked), and a
  `refs/tags/*` tag ruleset (tag update and deletion blocked). Configure Repository Admin on the bypass list
  (`always`), which both guards against other collaborators/accidents and provides the human repair path for emergency
  direct pushes to `master` and replacement `release/<tag>-*` branch creation after a failed release. **In App mode,
  also add the App as a bypass actor (`always`) of all three rulesets**: the App is not the owner, so without it merges
  through the API and the creation of release branches and tags can be blocked. `doctor` cannot test rulesets. **The Gateway's ref
  allowlist is the real enforcement.** Keep `jchaos` free of `.github/workflows`, so that pushes to it start no CI.
* Target host: Linux x64, 16 cores, 32 GB RAM, 250 GB disk, with **rootless Podman** as the container runtime and a
  JDK 25 (LTS) or newer to run the daemon (the Quarkus `fast-jar` is deployed to `$JCHAOS_HOME/app/` and started with
  `java -Duser.timezone=UTC -jar app/quarkus-run.jar`). The daemon's JVM heap is capped (default `-Xmx1g`), since all heavy work runs in containers.
* **Time zone: everything is UTC.** The JVM must run in UTC (`-Duser.timezone=UTC`, which the systemd unit passes in
  `ExecStart`). The daemon refuses to start in any other JVM time zone. Log timestamps, log file rotation dates
  (`jchaosd.log.<yyyy-MM-dd>`), the log retention rule and the daily scan all use UTC. Without the flag, Quarkus and the
  file handler would use the host's zone.
* Installed as a systemd **user** service `jchaosd.service` of a dedicated unprivileged `jchaos` account, with
  lingering enabled (`loginctl enable-linger jchaos`) so it starts at boot, and with subuid/subgid ranges allocated so
  rootless Podman works. Unit specification:
  * `[Unit]`: `Description=jchaos daemon`, `After=network-online.target time-sync.target`, `Wants=network-online.target time-sync.target`, `StartLimitIntervalSec=300s`, `StartLimitBurst=5` (retries startup check failures such as temporary proxy or image outages up to 5 times over 5 minutes before entering the failed state).
  * `[Service]`: `Type=exec`, `ExecStart=/usr/bin/java -Duser.timezone=UTC -Xmx1g -jar /var/jchaos/app/quarkus-run.jar`, `Restart=on-failure`, `RestartSec=10s`, `SuccessExitStatus=143` (since SIGTERM ends the JVM with exit status 143; without this, clean stops are logged as failures by systemd), `TimeoutStopSec=660s` (11 min, exceeding the `shutdown.grace` of 10 min), `UMask=0077` (ensures every file created in `$JCHAOS_HOME`, `state.db` and WAL files, the lock file, `jchaos.properties`, and `logs/` is owner-only 0700/0600), `LimitNOFILE=65536`, `NoNewPrivileges=yes`, and `EnvironmentFile=%h/.config/jchaos/jchaos.env` (mode 0600, holding `BOB_API_KEY` and either `GITHUB_API_KEY` in PAT mode or `GITHUB_APP_CLIENT_ID`, `GITHUB_APP_PRIVATE_KEY_FILE` and optionally `GITHUB_APP_INSTALLATION_ID` in App mode). Sandboxing directives that restrict user namespaces or mounts (`ProtectSystem=`, `ProtectHome=`, `PrivateUsers=`) are omitted because they break rootless Podman user namespaces.
  * `[Install]`: `WantedBy=default.target`.
  Crash and reboot behaviour is specified in [section 3.4](daemon-design.md#34-crash-and-reboot-recovery).
* With the defaults the host runs 3 containers at 5 build jobs and 9 GB each, 20 GB of ccache, and a 40 GB
  free-space guard.
* **Egress proxy and network.** The operator runs the host-side allowlist HTTPS proxy (CONNECT only, hosts from
  `proxy.allowed-hosts`) and the internal Podman network (`network.name`) that agent and release containers join
  ([section 7.2](agent-containers.md#network-egress)). Both are part of the deployment and are checked by `doctor` and at
  daemon startup.
* **Stage first.** A new installation starts in `stage` mode (the default of `jchaos.mode`). The operator reviews the
  triage output on GitHub and then promotes the daemon by setting `jchaos.mode=production` and restarting the service
  ([section 3.5.3](daemon-design.md#353-promotion-to-production)). The repository settings above must be in place before
  promotion, because stage mode never pushes or merges and so does not exercise them.
* `jchaosctl` (a Quarkus Picocli command-mode application built from the same module as the daemon) offers: `status`, `jobs`,
  `pause`, `resume`, `scan-now`, `cancel <bug>`, `release-verify <tag> <branch>`, `gc`, `doctor`. `status`, `jobs`, and `doctor` read the SQLite database
  read-only. `pause`, `resume`, `cancel`, `scan-now`, `release-verify`, and `gc` hand their request to the daemon through
  `$JCHAOS_HOME/commands/` files ([section 3.1](daemon-design.md#31-process-model)). `status` and `doctor` report the
  active mode. `jchaosctl` never writes to GitHub directly. There is no `requeue` command: production mode has no human
  retry of candidates. A failed release is recorded, and is verified again only by an explicit `release-verify` after the
  operator has fixed `master` and created a replacement `release/<tag>-*` branch
  ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)).
* `doctor` checks that rootless Podman works, that git is version 2.45.1 or later ([section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)), that the daemon's files and directories are private to the service user (`file permissions`), image presence, that the host meets the sizing in this section, disk space, token scopes (in App mode the `github app` check instead: it mints an installation token and compares the installation's permissions and repository selection with the required and prohibited sets), clock skew, and database integrity, and the **`master` seed** (`MasterSeedCheck`, skipped if the local mirror is not yet cloned/fetched): `.github/workflows/main.yml` and `make/autoconf/version-numbers` exist on `master`, `version-numbers` parses, and its `feature` and `interim` version values are consistent with the first unreleased `release.schedule` entry ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)). `doctor` also checks the egress proxy and the internal network (every exact host of `proxy.allowed-hosts` succeeds, wildcard entries are not probed, and the fixed host `example.org`, which must never be allowed, is refused), that every label of the vocabulary in [section 4.3](state-model.md#43-label-vocabulary) exists (including `review:approved` and `ci:safe-to-merge`), and that the image carries its Bob version label (`jchaos.bob-version`). The daemon runs the same checks at startup. At startup, the git version, rootless Podman, the presence and Bob version label of the image `jchaos-agent:<image.tag>`, and the egress proxy and internal network are **fatal**: if one fails, the daemon refuses to start (exit status 1, with the name of the failed check in the message) and so dispatches nothing. The `token scopes` and `clock skew` checks need the GitHub REST client and run in `doctor` and at startup. A prohibited or missing token scope, or a clock skew above 300 s, is **fatal** at startup. When GitHub is unreachable or rate limited the two checks cannot run: they report `SKIPPED` (not `FAIL`), the daemon logs a warning and starts anyway, so that it survives a GitHub outage ([section 3.4](daemon-design.md#34-crash-and-reboot-recovery)).
