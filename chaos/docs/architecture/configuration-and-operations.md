[← Architecture overview](../architecture.md)

# 10. Configuration and Operations

## 10.1 `chaos.properties` (defaults)

`$JCHAOS_HOME/chaos.properties` is a standard Quarkus/SmallRye Config source (see [section 3.1](daemon-design.md#31-process-model)).
All application keys are under the `chaos.` prefix and are bound to a typed `@ConfigMapping`. Any key can be overridden
by a system property or an environment variable (for example `CHAOS_LIMITS_MAX_CONTAINERS`), and a missing or invalid
value fails startup. Durations use the `60s` / `5m` / `4h` form. The Quarkus settings that the design depends on
(`quarkus.http.host-enabled=false`, `quarkus.scheduler.start-mode=halted`) are fixed in the packaged
`application.properties` and are not operator settings.

| Key (prefix `chaos.`) | Default | Meaning |
|-----------------------|---------|---------|
| `mode` | `stage` | Operating mode, `stage` or `production`. In `stage` the daemon only ingests and triages, and holds accepted candidates as `staged` for human review. It starts no `author`, `review`, `fix`, or `release` job and performs no push, PR, review, merge, or tag ([section 3.5](daemon-design.md#35-operating-modes)). Read at startup only |
| `scan.cron` | `0 0 2 * * ?` | Daily scan time, a Quartz-style cron expression in host local time (02:00) |
| `scan.since` | 30 days before the first run | First-scan start date for `openjdk/jdk` commits and the earliest release schedule date considered. Fixed in `sync_state` at the first scan, so it does not move ([section 6](daily-scan.md)) |
| `release.schedule` | the 2027 table of [section 5.4.1](jobs-and-scheduling.md#541-release-schedule) | Comma-separated `<date>=<version>` entries (for example `2027-01-19=11.0.34,2027-02-16=11.0.35`), the dates being the third Tuesday of the month in host local time. The tag name is `jdk-<version>-ga`. Read at startup only. A missing, malformed, or unsorted list fails startup, as does a version whose feature and interim components are not 11 and 0 |
| `release.version-bump-days` | `3` | Days before a scheduled release date when the daemon opens the version-bump PR ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)) |
| `watch.interval` | `60s` | Ledger watch period |
| `supervisor.interval` | `5s` | Supervisor tick |
| `limits.max-containers` | `3` | Concurrent agent containers |
| `limits.max-triage-containers` | `2` | At most this many of the containers may run `triage` jobs ([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)) |
| `limits.build-jobs` | cores / `max-containers` | `make JOBS` per container |
| `limits.memory-gb` | `9` | `--memory` per container (3 containers on a 32 GB host) |
| `limits.max-open-prs` | `15` | Open backport PR ceiling |
| `limits.max-attempts` | `3` | Attempts per job kind per candidate |
| `limits.max-fix-attempts` | `3` | Fix jobs per PR, including those ending in `CI_UNRELATED` |
| `limits.max-ci-retriggers` | `2` | Empty-commit CI retriggers per PR after a `CI_UNRELATED` fix result ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) |
| `limits.max-prerequisite-depth` | `5` | Longest prerequisite chain of one candidate ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)) |
| `limits.ccache-gb` | `20` | Size cap for the shared ccache volume |
| `limits.min-free-gb` | `40` | Disk guard threshold |
| `policy.stale-pr-days` | `14` | Close PRs with no progress |
| `repo.slug` | `jiekang/jchaos` | Target repository |
| `repo.base-branch` | `master` | PR target, merge base, and the branch that release branches are cut from. Must not be `jchaos`, which holds only the chaos system ([section 2.1](../architecture.md#21-branch-model)) |
| `repo.release-branch-prefix` | `release/` | Prefix of release branches (`<prefix><tag>-<short-sha>`), on which release tags are created ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)) |
| `repo.tag-prefix` | empty | Optional prefix for release tag names (default: `jdk-<version>-ga` unchanged) |
| `image.tag` | pinned | Agent image tag |
| `bob.max-turns.<kind>` | `triage` 60, `review` 150, `fix` 200, `author` 300 | `--max-turns` passed to `bob run` for each job kind. Initial values, to be tuned in stage mode (`review` now includes a build and test re-run) |
| `bob.max-cost.<kind>` | `triage` 5, `review` 20, `fix` 30, `author` 50 | `--max-cost` (Bobcoins) passed to `bob run` for each job kind. Initial values, to be tuned in stage mode. There is **no global or daily spend cap**: per-job caps and the concurrency cap are the only limits, and the daily report states the cost used |
| `ci.workflow` | `main.yml` | Existing OpenJDK workflow (`OpenJDK GHA Sanity Checks`) used as the build and test gate |
| `ci.timeout` | `240m` | Longest wait for a CI run on a head SHA before the gate raises an alert and treats the run as failed |

## 10.2 Deployment

* **Build and deploy from the `jchaos` branch.** The `jchaosd` and `chaosctl` fast-jar, `chaos/docker/Dockerfile.agent`,
  `chaos/skills/`, and `chaos/scripts/` are built from the `jchaos` branch (not `master`, which holds only the JDK tree).
  The operator checks out `jchaos`, builds the app into `$JCHAOS_HOME/app/`, and builds the agent image with
  `podman build -f chaos/docker/Dockerfile.agent`. The daemon never updates its own code or the image.
* **Repository settings.** The daemon uses the repository owner's account (`jiekang`) with a fine-grained token
  ([section 11](security-model.md#11-security-model)). Protect `master` (no force pushes, no branch deletion, and no
  required approving review) and add a branch ruleset for `release/*` (updates, force pushes, and deletion blocked) and a
  tag ruleset (tag update and deletion blocked). Because the daemon identity is the owner, these rules are configured
  with the owner on the bypass list, so they guard against other collaborators and accidents. **The Gateway's ref
  allowlist is the real enforcement.** Keep `jchaos` free of `.github/workflows`, so that pushes to it start no CI.
* Target host: Linux x64, 16 cores, 32 GB RAM, 250 GB disk, with **rootless Podman** as the container runtime and a
  JDK 21 or newer to run the daemon (the Quarkus `fast-jar` is deployed to `$JCHAOS_HOME/app/` and started with
  `java -jar app/quarkus-run.jar`). The daemon's JVM heap is capped (default `-Xmx1g`), since all heavy work runs in containers.
* Installed as a systemd **user** service `jchaosd.service` of a dedicated unprivileged `jchaos` account, with
  lingering enabled (`loginctl enable-linger jchaos`) so it starts at boot, and with subuid/subgid ranges allocated so
  rootless Podman works. `Restart=on-failure`, `After=network-online.target time-sync.target`, `NoNewPrivileges=yes`,
  `TimeoutStopSec` greater than the shutdown grace period (default 10 min, so 11 min), and an `EnvironmentFile=` (mode 0600, under the
  account's home) holding `GITHUB_API_KEY` and `BOB_API_KEY` (an Inference-scope Bob API key). Crash and reboot behaviour is specified in
  [section 3.4](daemon-design.md#34-crash-and-reboot-recovery).
* With the defaults the host runs 3 containers at 5 build jobs and 9 GB each, 20 GB of ccache, and a 40 GB
  free-space guard.
* **Stage first.** A new installation starts in `stage` mode (the default of `chaos.mode`). The operator reviews the
  triage output on GitHub and then promotes the daemon by setting `chaos.mode=production` and restarting the service
  ([section 3.5.3](daemon-design.md#353-promotion-to-production)). The repository settings above must be in place before
  promotion, because stage mode never pushes or merges and so does not exercise them.
* `chaosctl` (a Quarkus Picocli command-mode application built from the same module as the daemon) offers: `status`, `jobs`,
  `pause`, `resume`, `scan-now`, `cancel <bug>`, `release-retry <tag>`, `gc`, `doctor`. `status`, `jobs`, and `doctor` read the SQLite database
  read-only. `pause`, `resume`, `cancel`, `scan-now`, `release-retry`, and `gc` hand their request to the daemon through
  `$JCHAOS_HOME/commands/` files ([section 3.1](daemon-design.md#31-process-model)). `status` and `doctor` report the
  active mode. It never writes to GitHub directly. There is no `requeue` command: production mode has no human
  retry of candidates. A failed release is recorded, and is repeated only by an explicit `release-retry` after a fix has been
  merged ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)).
* `doctor` checks that rootless Podman works, image presence, that the host meets the sizing in this section, disk space, token scopes, clock skew, and database integrity, and the **`master` seed**: `make/autoconf/version-numbers` and `.github/workflows/main.yml` exist on `master`, the version values parse, and they are consistent with the first unreleased `release.schedule` entry ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)). The daemon runs the same checks at startup and does not dispatch until Podman and the clock pass.
