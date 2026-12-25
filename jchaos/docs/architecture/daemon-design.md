[← Architecture overview](../architecture.md)

# 3. Daemon Design (`jchaosd`)

## 3.1 Process model

* A single **Quarkus application** (`jchaosd`) running in JVM mode on a current LTS JDK (25 or newer, for virtual
  threads), packaged as a Quarkus `fast-jar`. It is run as a systemd user service (`Restart=on-failure`, `SuccessExitStatus=143`) by an
  unprivileged account that runs **rootless Podman** (see [section 10.2](configuration-and-operations.md#102-deployment) and
  [section 11](security-model.md#11-security-model)). The daemon's own JDK is unrelated to the JDK 11 being maintained.
 * The six components of [section 3.2](#32-components) are CDI beans (`@ApplicationScoped`). The background clocks of the system
  (daily scan cron in UTC, 5m scan retry and catch-up via `ScanRetryScheduler`, watcher and Publication Loop every `jchaos.watch.interval`,
  supervisor and dispatcher every `jchaos.supervisor.interval`, 5m `DiskGuard` pruning, 1h `BackupService`, and 5m alert evaluation)
  are `@Scheduled` methods of the Quarkus Scheduler (`quarkus-scheduler`) with `concurrentExecution = SKIP`, so a slow tick is never overlapped by itself.
* Blocking work (git and `podman` CLI subprocesses, HTTPS, JDBC) runs on **virtual threads**
  (`quarkus.virtual-threads.enabled=true`), never on the Vert.x event loop (`@RunOnVirtualThread` is not required on individual methods as scheduled ticks and tasks run on standard managed worker/virtual threads).
* **Single SQLite writer by construction**: the `StateStore` bean owns the only write connection and serialises all
  write transactions through one dedicated writer thread. Components never hold their own connections. Read-only
  queries use separate read connections (WAL permits concurrent readers). Job state transitions are
  compare-and-set transactions (`UPDATE ... WHERE state = <expected>`), so concurrent ticks cannot double-dispatch.
* A **single-instance lock** (an exclusive OS lock taken with `FileChannel.tryLock()` on `$JCHAOS_HOME/jchaosd.lock`)
  prevents two daemons from running. The kernel releases it when the process dies, however it dies.
* Configuration comes from `$JCHAOS_HOME/jchaos.properties`, read by SmallRye Config and bound to a typed
  `@ConfigMapping(prefix = "jchaos")` interface that is validated at startup (a missing or invalid key fails the boot).
  Secrets come only from the environment (systemd `EnvironmentFile` with mode 0600) and are never written to
  `jchaos.properties`.
* **Operator commands never write state directly.** `jchaosctl` opens `state.db` read-only. The commands that change
  anything (`pause`, `resume`, `cancel <bug>`, `scan-now`, `release-verify <tag> <branch>`, `gc`) write a small JSON file into
  `$JCHAOS_HOME/commands/` (atomic rename), and the daemon's supervisor tick consumes and deletes each file through the
  `StateStore` writer, so the single-writer rule holds. `pause` and `resume` also create and remove the `$JCHAOS_HOME/PAUSE`
  file as well as setting `dispatch_paused`, which works even while the daemon is down; `DispatchRules` honours the file
  independently, and `jchaosctl status` prints `paused (PAUSE file)` when it exists. If the daemon is not running, command
  files wait until it starts.
* **No listeners**: no Quarkus HTTP extension is on the classpath (and `quarkus.http.host-enabled` is not set), and no management
  interface, health endpoint, or metrics endpoint is exposed ([section 11](security-model.md#11-security-model)). Liveness is observed
  through the `last_watch_ok` heartbeat ([section 12](observability.md#12-observability)) and `jchaosctl doctor`.

### 3.1.1 Quarkus building blocks

| Concern | Realisation |
|---------|-------------|
| Scheduling | `quarkus-scheduler`: `@Scheduled(cron = "{jchaos.scan.cron}")` for the daily scan, `@Scheduled(every = "5m", identity = "jchaos-scan-retry")` via `ScanRetryScheduler` for retrying failed scans and runtime catch-up, `@Scheduled(every = "{jchaos.watch.interval}")` for the watcher and again for the Publication Loop, `@Scheduled(every = "{jchaos.supervisor.interval}")` for the supervisor and dispatcher, `@Scheduled(every = "5m", identity = "jchaos-disk-guard")` for `DiskGuard` pruning, `@Scheduled(every = "1h", identity = "jchaos-backup")` for `BackupService`, and `@Scheduled(every = "5m")` (a constant, not configurable) for alert evaluation. Every tick skips itself while the previous run is still going; the Publication Loop logs a WARN for each tick it skips, with the time the running pass has taken, so a pass longer than `jchaos.watch.interval` is visible. The scheduler starts halted (`quarkus.scheduler.start-mode=halted`) and is resumed only when the recovery pass completes ([section 3.4.3](#343-recovery-pass)). |
| Lifecycle | Started explicitly from the Picocli entry point (`JchaosCommand` with no subcommand), not a `StartupEvent` handler (so that `jchaosctl` does not initialize daemon beans). Startup checks and DB integrity check/move-aside run before store initialization. A `@Observes ShutdownEvent` handler performs the graceful drain of [section 3.3](#33-lifecycle-and-recovery). |
| Persistence | SQLite through the `sqlite-jdbc` driver, with WAL. Quarkus has no built-in SQLite datasource, so `StateStore` opens its connections programmatically and runs the numbered migrations ([section 4.5](state-model.md#45-sqlite-schema-logical)) with Flyway through its Java API. |
| GitHub access | JDK `HttpClient` (with Jackson JSON) in the GitHub Gateway only, with explicit connect and read timeouts, conditional requests (`If-None-Match`), and rate-limit handling. |
| Subprocesses | `git` and `podman` run through a small `ProcessRunner` helper on `ProcessBuilder`, with explicit timeouts, no shell, and secrets passed only through the child environment. |
| Validation | `result.json` is validated against its JSON schema ([section 7.3](agent-containers.md#73-resultjson-contract)) with a JSON Schema validator library. |
| Logging | `quarkus-logging-json` with MDC fields (`job_id`, `bug_id`, `kind`, `event`) and a log filter that redacts secrets ([section 12](observability.md#12-observability)). |
| Operator CLI | `jchaosctl` is a Quarkus Picocli command-mode entry point built from the same module. It shares the schema classes, opens the database read-only, and does not start the scheduler or the daemon beans. State-changing commands go through `$JCHAOS_HOME/commands/` files, as described above ([section 10.2](configuration-and-operations.md#102-deployment)). |
| Packaging | JVM-mode `fast-jar` only. A native image is not used, because the daemon is dominated by subprocess and JDBC work and gains little from it. |

## 3.2 Components

| Component | Responsibility |
|-----------|----------------|
| **Daily Scheduler** | Fires the daily scan at the configured time (in UTC) and on startup if the last scan is older than 24 h (startup catch-up on the main thread). A 5-minute periodic tick via `ScanRetryScheduler` retries failed scans and triggers runtime catch-up scans if a scan is missed (e.g. host suspend). Runs ingest and candidate creation, which makes `triage` jobs for every new commit ([section 6](daily-scan.md)). The Publication Loop then publishes the candidate list. It makes no triage decision itself and writes nothing to GitHub. |
| **Ledger Watcher** | Every 60 s, reconciles SQLite with GitHub ([section 4.4](state-model.md#44-watch-cycle-every-60-s)) and converts any detected change into zero or more `jobs` rows. Pure decision logic with no side effects beyond the database. |
| **Publication Loop** | Every `watch.interval`, publishes what SQLite holds and GitHub lacks: the label bootstrap and control issue, candidate issues and their labels, bodies and open or closed state, the daily scan summary, and the daily report. A reconciler with a per-candidate published signature, so a crash repeats idempotent calls and never duplicates an object ([section 4.4.1](state-model.md#441-publication-pass)). It records `github_unreachable` outages. |
| **Alert Evaluator** | Every 5 minutes, evaluates the alert rules of [section 12](observability.md#12-observability) and opens or comments on the `[jchaos] ALERT` issue. Independent of the Publication Loop, so a stuck publication cannot silence alerts. |
| **Dispatcher** | Picks queued jobs in priority order while respecting the operating mode ([section 3.5](#35-operating-modes)), the concurrency cap, per-bug exclusivity, the open-PR ceiling, and the pause flag. |
| **Container Supervisor** | Creates, monitors, times out, and reaps containers. Implements crash detection (OOM, SEGV, timeouts, runtime errors), collects `result.json` and logs, reaps containers, and enforces attempt accounting and retry backoff ([section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies)). |
| **Merge Gate** | Evaluates the deterministic merge conditions on the daemon side before any merge, including the GitHub Actions build and test results for the PR head ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). It also owns the **CI waiver check**: it validates the result of a `ci-assess` agent against conditions W1 to W6 and, only if all hold, records the waiver that lets G4 pass for one head SHA and run ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). The agent never marks a PR itself. |
| **GitHub Gateway** | The only code that holds `GITHUB_API_KEY`. Wraps REST and authenticated git push with conditional requests, rate-limit handling, and idempotent operations. It paces content-creating calls (issues, comments) to at most one every 5 seconds and backs off on GitHub's secondary rate limits, because the first scan can create hundreds of candidate issues. In stage mode it refuses every operation that changes code, PRs, or refs ([section 3.5](#35-operating-modes)). |

## 3.3 Lifecycle and recovery

1. **Startup** (Picocli daemon entry point `JchaosCommand`): check that the JVM time zone is UTC (refuse to start otherwise, [section 10.2](configuration-and-operations.md#102-deployment)), check the credentials, run the startup checks (git version, rootless Podman, the image and its Bob version label, the egress proxy and network; any failure refuses the start, [section 10.2](configuration-and-operations.md#102-deployment)), acquire lock, run `PRAGMA integrity_check` on `state.db` and move aside if unusable before store initialization, open the database, run migrations, run a *recovery pass* while the
   Quarkus scheduler is still halted, resume the scheduler, and run the first/catch-up scan if due (`DaemonLifecycle.start()` via `catchUpIfNeeded()`; with a new mirror, start blocks on cloning the mirror).
2. **Recovery pass**: repairs local state, harvests finished work, requeues lost work, and reconciles interrupted
   GitHub operations, in the fixed order given in [section 3.4](#34-crash-and-reboot-recovery).
3. **Steady state**: the three clocks in [section 1](../architecture.md#1-executive-summary). Log retention ([section 12](observability.md)) runs on its own thread, once at startup and then every 24 hours, and is stopped with the daemon. It does not depend on the scheduler.
4. **Shutdown (SIGTERM)**: the JVM shutdown hook triggers Quarkus shutdown, whose `ShutdownEvent` handler pauses the
   scheduler (stop dispatching), lets running containers finish up to a grace period (`shutdown.grace`, default 10 min), then stops them
   and marks their jobs `INTERRUPTED` so they requeue without consuming an attempt. Finally it closes the database
   and releases the lock. The systemd unit's `TimeoutStopSec` is longer than the grace period
   ([section 10.2](configuration-and-operations.md#102-deployment)), so systemd never kills the daemon mid-shutdown.
5. **Pause**: the existence of `$JCHAOS_HOME/PAUSE`, or the `jchaos-paused` label on the control issue
   ([section 4.3](state-model.md#43-label-vocabulary)), blocks dispatching only: running jobs finish and their results and PRs
   are published, while queued jobs wait until resume, and the watcher stays alive.
   These are the only human controls that production mode honours.

## 3.4 Crash and reboot recovery

The same recovery pass handles a daemon crash, `SIGKILL`, OOM kill, and a host reboot or power loss. After a reboot
every container is gone, since rootless Podman runtime state under `/run/user/<uid>` does not survive. After a daemon-only
crash (such as `SIGKILL`), there is no `daemon_stopped` event, the kernel releases the lock file so the restarted process
takes it over, systemd restarts the daemon after 10 s, running containers survive and are reattached, and the recovery
pass takes on the order of 90 s. The pass makes no assumption about which case applies. It determines the facts
from disk, Podman, and GitHub.

### 3.4.1 Principles

* **GitHub is authoritative for external side effects.** Before creating an issue, branch, PR, review, or merge, the
  Gateway looks the object up by its machine-readable marker or deterministic name (`[backport] JDK-<id>`,
  `backport/JDK-<id>-<slug>`, `<!-- jchaos:v1 ... -->`). It creates the object only if the lookup finds nothing.
  A crash between the GitHub call and the SQLite commit therefore never produces a duplicate.
* **Finished work is never discarded.** A valid `result.json` outranks the absence of a live container.
* **Infrastructure faults do not consume attempts.** Only a job that ran to a failure of its own counts against
  `limits.max-attempts`.
* **Recovery is idempotent.** A crash during the recovery pass is handled by running the pass again.

### 3.4.2 Detecting a reboot

The daemon stores the kernel boot ID (`/proc/sys/kernel/random/boot_id`) in `sync_state` (`boot_id`) at every startup.
If the stored value differs from the current one, the host rebooted. An equal value means the daemon alone restarted.
This distinction is used for attempt accounting in step 4 and for logging.

### 3.4.3 Recovery pass

The steps run in this order, before the dispatcher and watcher start.

| # | Step | Action |
|---|------|--------|
| 1 | **Repair git** | Remove stale `*.lock` files in `mirror.git`, run `git worktree prune` (never `git worktree remove`, and never git inside an agent-writable directory, [section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)), and run `git fsck --connectivity-only` on the mirror. If the mirror is corrupt, move it aside and re-clone it from `origin` (`jiekang/jchaos`, including `master`, its `release/*` branches, and its release tags) and `openjdk/jdk`. Any unpushed intake ref (`refs/jchaos/intake/<job_id>`) for a `SUCCEEDED`/`READY` author or fix job is restored by re-fetching from its retained `jobs/<job_id>/result.bundle` (kept for 14 days under `retention.job-logs`); if the bundle is missing or corrupt, the job is requeued (no attempt consumed). A release tag created locally but not yet pushed is recreated from the `intent` event by step 6. |
| 2 | **Check SQLite** | DB integrity check/move-aside runs at startup before store initialization. In recovery step 2, if the database was moved aside or rebuilt, rebuild `candidates` from the `jchaos:v1` markers on `backport` issues ([section 4.2](state-model.md#42-one-issue-per-candidate)), best effort: `bug_id` and `upstream_commit` come from the marker, `title`, `security` (the `cpu-security` label), and `issue_number` from the issue, `status` from its `status:*` label, and `branch` and `pr_number` from the PR marker. The triage rationale, the prerequisites, the jobs (and so the attempt counts), and the `events` for the lost period are lost, and the daemon raises an alert. An operator may restore a backup from `$JCHAOS_HOME/backups/` instead. |
| 3 | **Harvest results** | For each `RUNNING` job, check `jobs/<job_id>/result.json`. If it exists and passes schema validation (and the container exit is unknown or 0), process it as a normal completion (the daemon-side checks of [section 8.2](pull-request-lifecycle.md#82-opening-a-pr) still apply). |
| 4 | **Reattach or requeue** | For each remaining `RUNNING` job, list containers by the `jchaos.job_id` label. If the container is alive (daemon-only crash), reattach and keep the timeout measured from `started_at`. Otherwise (or if a recorded `container_id` is missing in Podman), mark the job `LOST` immediately (even if the lease has not expired) and requeue it. If the host rebooted or an infra fault occurred, the requeue does **not** increment `attempt`, behaving like `INTERRUPTED`. In a daemon-only crash with a dead container that died from workload faults (e.g. OOM, crash), the attempt is incremented as `FAILED` ([section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies)). A job requeued by recovery this way gets a fresh worktree, as in step 5. |
| 5 | **Reset job workspaces** | For each requeued job, delete `worktrees/<job_id>/`, `jobs/<job_id>/` and `intake/<job_id>.git/` by recorded path (without following symlinks), delete its `refs/jchaos/intake/<job_id>` ref in the mirror, delete any local branch it created, and recreate the worktree from the current `master` tip (or from the PR branch tip for `fix` jobs, or from the recorded release branch at `base_sha` for `release` jobs). Containers and worktrees with no matching non-terminal job are removed. Worktrees of `FAILED` jobs within their `retention.failed-worktree` window are kept, and so are the job directories of `SUCCEEDED` jobs within their `retention.job-logs` window (with their intake refs). The pass also lists `refs/jchaos/intake/*` in the mirror and deletes every ref whose job row is missing or whose job is not `SUCCEEDED` ([section 9](workspaces-and-git.md)). |
| 6 | **Reconcile GitHub** | For each candidate in a transitional state, compare SQLite with GitHub and complete the interrupted step. The cases are in the table below. |
| 7 | **Release the dispatcher** | Create any missing labels and the `[jchaos] Control` issue ([section 4.3](state-model.md#43-label-vocabulary); an unreachable GitHub logs a warning and does not refuse the start, and the Publication Loop repeats it), run the stale-PR janitor once ([section 8.4](pull-request-lifecycle.md#84-terminal-outcomes), production mode only), and only now resume the Quarkus scheduler, which starts the supervisor, watcher, publication, alert, and dispatcher ticks. The watcher's first cycle ignores the stored watermark and ETags (a full read), because a crash may have occurred between processing a change and committing the watermark. In stage mode, steps 3 and 6 skip every action that would push, open a PR, review, merge, or tag ([section 3.5.4](#354-restrictions-in-stage-mode)), and those items wait until the daemon runs in production mode. |

### 3.4.4 GitHub reconciliation cases

| SQLite shows | GitHub shows | Recovery action |
|--------------|--------------|-----------------|
| `AUTHORING` with a `READY` result, no `branch` | No `backport/*` branch | Run the pre-push checks of [section 8.2](pull-request-lifecycle.md#82-opening-a-pr) and push. If the mirror was re-cloned and `refs/jchaos/intake/<job_id>` is missing, re-fetch it from `jobs/<job_id>/result.bundle`; if missing or corrupt, requeue the author job (no attempt consumed). |
| `AUTHORING` with a `READY` result | Branch exists, no PR | Verify the branch head equals `head_sha`, then open the PR and record `pr_number`. |
| `AUTHORING` with a `READY` result | Branch and PR exist | Record `branch` and `pr_number`, set `status:pr-open`, and skip creation. |
| Branch exists but head differs from the recorded `head_sha` | Any | Treat the remote branch as stale. Do not force-push. Requeue the author job (no attempt consumed) and let it use a fresh branch suffix. |
| Candidate with no `issue_number` | Issue with the marker exists | Adopt the issue and record `issue_number`. |
| Candidate with no `issue_number` | No issue | Create it. (This case is not special: the Publication Loop does it in every pass for any such candidate, [section 4.4.1](state-model.md#441-publication-pass).) |
| `MERGING` | PR merged | Record `merge_commit`, close the issue, set `status:merged`, delete the branch. |
| `MERGING` | PR still open | Re-evaluate the gates from scratch (G5 applies), then merge or return to the merge train. |
| Posted review not recorded | Review with the daemon's identity and a matching head SHA exists | Record it and do not post again. |
| Release branch `intent` recorded, no result | No `release/<tag>-<short-sha>` branch | Push the branch at the recorded `base_sha` ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). `master` having moved on is irrelevant. |
| Release branch `intent` recorded, no result | Branch exists at `base_sha` | Record it and look up its CI run by `head_sha` and `head_branch`. |
| Release branch `intent` recorded, no result | Branch exists at a different commit | Raise an alert and do nothing. Release branches are never updated. |
| Release `intent` for the tag recorded (the release job is terminal), no result | Tag absent on `origin` | If the release job and the CI run both succeeded, create and push the annotated tag on the release branch tip, or at `base_sha` if the tip differs. Otherwise record `verification_failed` and create no tag ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). |
| Release `intent` for the tag recorded, no result | Tag exists on `origin` at `base_sha` | Record the tag and finish the release. |
| Release `intent` for the tag recorded, no result | Tag exists on `origin` at a different commit | Raise an alert, record `tag_conflict`, and do nothing. Tags are never moved, and a `tag_conflict` has no automated recovery ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). |
| `release_bump:<tag>` intent recorded, no result | No `release-prep/<version>` branch | Recompute the one-line edit on the current `master` tip (or at the recorded base), push the branch, and open the PR ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)). |
| `release_bump:<tag>` intent recorded | Branch exists, no PR | Verify the branch head holds the expected commit, then open the PR and record `bump_pr`. |
| `release_bump:<tag>` intent recorded | Branch and PR exist | Record them and skip creation. |
| `fix` result `CI_UNRELATED` processed | Failed jobs not re-run, or retrigger commit not on the PR branch | Verify the branch head still equals the head the job started from, run the failed jobs of its CI run again (or, if there is no completed run, push the empty commit), and increment `ci_retriggers` (for the commit, the `intent` event is the guard against pushing twice. A re-run that was accepted but not recorded is seen as an unfinished run, so the commit is pushed instead). |
| `ci-assess` result accepted, `ci_waiver_granted` recorded in `ci_runs` | PR comment `ci-waiver:<head_sha>` or label `ci:safe-to-merge` missing | Post the comment (found by its hidden key line, so never twice) and set the label, provided the PR head still equals `head_sha`. If the head moved, set neither and leave the waiver row, which no longer applies (G5). |
| `ci-assess` job `RUNNING` or result harvested, no waiver decision yet | PR head differs from the job's `head_sha` | Record the result as `ci_assessed`, decide no waiver (W5), and let the trigger table apply to the new head. |
| Label mismatch | `status:*` differs from SQLite | SQLite wins and the label is rewritten, as in [section 4.3](state-model.md#43-label-vocabulary). |

### 3.4.5 Supporting requirements

* **Durable job transitions.** The `jobs` state transitions (`QUEUED` to `RUNNING`, terminal states), the `READY`
  result, and the `intent` and `intent_done` events are committed with `synchronous=FULL`, so a power loss cannot lose
  a recorded transition or intent that GitHub or a container already reflects. An `intent_done` event names the
  `intent` event it completes in its `intent` detail field (the id of that event). Other writes use `synchronous=NORMAL`
  ([section 4.5](state-model.md#45-sqlite-schema-logical)).
* **Write the intent first.** Before a Gateway call with an external side effect, the daemon records an `events` row
  (`type=intent`, with the target name). After the call, it records the result. The reconciliation in step 6 starts
  from `intent` rows without a result.
* **Persisted backoff.** The retry delay of [section 5.3](jobs-and-scheduling.md#53-dispatch-rules) is stored as
  `jobs.not_before`, so a restart neither resets nor skips it.
* **Leases.** `lease_until` is renewed by the supervisor tick. Recovery treats a `RUNNING` job as dead only if its
  container is gone and the lease has expired or the boot ID changed.
* **Backups.** `state.db` is copied once per day with SQLite's online backup (`BACKUP TO` through the JDBC driver),
  keeping 7 copies in `$JCHAOS_HOME/backups/`.
  A restored backup is reconciled by step 6 like any other stale state.
* **Boot ordering.** The unit starts `After=network-online.target time-sync.target`, and the daemon's startup `doctor`
  checks ([section 10.2](configuration-and-operations.md#102-deployment)) refuse the start until rootless Podman is working,
  the image is present and the egress proxy and network pass. `Restart=on-failure` then retries the start. The clock is
  checked as well.

## 3.5 Operating modes

The daemon runs in exactly one of two modes, set by `jchaos.mode` ([section 10.1](configuration-and-operations.md#101-jchaosproperties-defaults)).
The mode is read at startup and cannot change while the daemon is running, so a change always passes through the
graceful shutdown and the recovery pass of [section 3.3](#33-lifecycle-and-recovery).

| Mode | Purpose |
|------|---------|
| `stage` (default) | Triage only. The daemon ingests upstream commits, triages every one with an agent, and publishes the verdicts, so a human can review the triage before anything is backported. It never produces code, PRs, or releases. **The only mode in which humans review.** The human reads and does not interact: only the operator kill switches work, as in production mode. |
| `production` | The full system described in the rest of this document, **fully autonomous**: no state waits for a human, and human labels and comments on candidates and PRs are ignored. Only the operator kill switches ([section 3.3](#33-lifecycle-and-recovery)) work. |

The default is `stage`, so a freshly installed or misconfigured daemon cannot push or merge anything. Production mode
must be chosen explicitly.

### 3.5.1 What runs in stage mode

| Part of the system | Stage mode |
|--------------------|------------|
| Daily scan steps 1 to 5 ([section 6](daily-scan.md)): fetch, enumerate, create candidates (and their `triage` jobs), security classification, publication of candidate issues and the daily summary | Runs as in production mode |
| `triage` jobs (T1) in agent containers | Runs as in production mode |
| Ledger watcher | Runs. It reads issues and labels (the control issue for `jchaos-paused`, and system labels so that human edits are reverted) and applies only trigger T1 |
| Supervisor, backups, disk guard, recovery pass, alerting, `jchaosctl` | Runs as in production mode |
| `author`, `review`, `fix`, `ci-assess`, and `release` jobs (T2 to T9 and T15), and the triggers T11 to T13 (merge, version-bump PR) | Never created and never dispatched |
| Merge train and Merge Gate | Does not run |
| Pushes of `backport/*`, `release-prep/*`, and `release/*` branches, PRs, reviews, merges, and release tags | Refused by the Gateway |

### 3.5.2 Staged candidates

A candidate whose verdict is `ACCEPT` from a `triage` job is not queued in stage mode. It is held with status `staged`
(mirrored as the `status:staged` label, [section 4.3](state-model.md#43-label-vocabulary)). `EXCLUDE` candidates and
candidates awaiting triage behave as in production mode. The high-water mark of the scan advances normally, so a stage
period is not re-scanned later.

In stage mode a human reviews what the system wrote and does not interact with it. The review consists of reading the
`[jchaos] Daily scan` summaries and the candidate issues, which carry the verdict, `security` flag, and rationale
([section 4.2](state-model.md#42-one-issue-per-candidate)). The system has no stage-mode labels, and `jchaos-paused` on
the control issue is the only human label. Errors (for example a triage prompt that excludes too much) are corrected by
changing the `triage-patch` skill on the `jchaos` branch and redeploying ([section 10.2](configuration-and-operations.md#102-deployment)).
A stage period ends when the operator decides, with no fixed length.

### 3.5.3 Promotion to production

1. The operator reviews the triage output and fixes the skill as needed.
2. The operator sets `jchaos.mode=production` and restarts `jchaosd` (graceful shutdown, then the normal recovery pass).
   `jchaosctl status` and `jchaosctl doctor` report the active mode.
3. The first watcher cycle in production mode moves every `staged` candidate to `queued` (`status:queued`), and T2
   creates its `author` job. `excluded` candidates stay as they are. From here on, behaviour is exactly
   that of the rest of this document. A release
   date that passed during the stage period is handled by the due rule of [section 5.4.1](jobs-and-scheduling.md#541-release-schedule)
   (only the latest due date is released).
   `cpu-security` candidates are dispatched first ([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)),
   and the open-PR ceiling throttles the initial burst.

Staged candidates are not re-triaged on promotion. Their stored verdict is used as it stands.

Returning from `production` to `stage` is allowed. The graceful shutdown stops running containers and marks their jobs
`INTERRUPTED`. In stage mode the remaining non-triage jobs stay `QUEUED` and open PRs stay open and untouched, and
all of them resume when production mode is restored.

### 3.5.4 Restrictions in stage mode

Stage mode is enforced in three independent places, so that a bug in one of them cannot cause a side effect:

* **Watcher**: it does not insert jobs for triggers T2 to T9 and T15, does not act on T11 to T13, and does not promote `staged` candidates.
* **Dispatcher**: it starts only jobs of kind `triage`, whatever is in the queue.
* **GitHub Gateway**: it allows only reads and the ledger writes, namely creating and updating candidate issues,
  labels, and comments, and the daily summary. It refuses `git push`, PR creation and update, reviews, merges,
  branch and tag creation, and branch deletion. A refused call is recorded in `events` with type `stage_blocked`.

In the recovery pass, steps 3 and 6 ([section 3.4.3](#343-recovery-pass)) skip the actions that fall under these
restrictions. A finished non-triage result found at startup is kept on disk and processed when the daemon next runs in
production mode.
