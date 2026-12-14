# jchaos implementation progress log

This file is for agents and people who resume the implementation. It records what is done, what was decided, and what
is left. It does not replace the contract: the documents in `jchaos/docs/` stay authoritative, and the rules of
`jchaos/docs/implementation.md` section 13.5 apply. Update this file at the end of every work package (WP) or session.

**Status (2026-12-14).** Phases 0 to 7 are complete and verified: 1055 tests with `verify`, 1103 with `verify -Pe2e`,
0 failures. **Phase 8 (operator-led acceptance) is in progress**: WP8.1 steps 1 to 4 pass, the rest is open (see
[`8.progress.md`](8.progress.md) for the working notes of that task). Branch: `jchaos`.

Commits: `3acd72cc40` (WP0 to WP1.2), `07a8818dae` (phase 1), `acad7c3428` (log retention, `SchemaColumnsTest`),
`e00a7bd024` (phase 2), `038c8f9e9c` (phase 3), `df76528441` (phases 4 to 6), `bf3e68da39` and `30dcc8606e` (phase 7).
Phase 8 work is uncommitted. Any commit needs the footer `Assisted-by: IBM Bob <version>`.

## 1. Completed phases

### Phase 0: prepare

Toolchain and repository check.

### Phase 1: foundations (committed `07a8818dae`, gate record 2026-11-27)

* **WP1.1 to WP1.2:** Maven module, config, `Markers`, `Clock`, and the frozen contracts (interfaces and records).
  Design gate closed 2026-11-23. All twelve doc change requests (DCR-1 to DCR-12) were applied to `jchaos/docs/`.
* **WP1.3 to WP1.6:** `StateStore` (SQLite, Flyway `V1__schema.sql`), `ProcessRunner`, `result.json` / `job.json`
  validators, lifecycle, lock file, `jchaosctl` skeleton, `Secrets`, log redaction.
* **Early start:** WP5.1 (schedule due rule), WP5.4 (`scripts/release.sh`).
* **Reviews:** conformance review 2026-11-23 (F1 to F16, fixed or documented), security review 2026-11-26 (S1 to S10).
  S1 added the trust boundary "the job repository belongs to the agent" (`workspaces-and-git.md` 9.1).
* **Decisions:** all times are UTC (`Clock.systemUTC()`, JVM runs with `-Duser.timezone=UTC`); `backport-skip`,
  `backport-accept`, T10 and the `skipped` status were removed (stage mode has no human input); the daemon always posts
  reviews as `COMMENT`; the daemon and `jchaosctl` are one application (no subcommand = daemon); the Maven wrapper lives
  in `jchaos/daemon/`; `systemd` needs `SuccessExitStatus=143` and `UMask=0077`.

### Phase 2: containers and git (committed `e00a7bd024`)

* **WP2.1 to WP2.7:** `GitMirrorManager`, `CliPodmanClient`, stub agent image and entrypoint, `BobOutcomeClassifier`,
  `ContainerSupervisor`, e2e profile with rootless Podman (11 scenarios), hardened `GitCommand`, intake repository.
* **Decisions (owner-confirmed 2026-12-02):** workspaces are reference clones (`objects/info/alternates`), not worktrees;
  every bind mount gets `:z`; the Bob key is visible in `podman inspect`, so inspect output and saved logs are redacted;
  skills are baked into the image (a skills, prompt or script change means a new `image.tag`); job directories of
  succeeded jobs are kept for `retention.job-logs` (14d); intake refs are deleted with the job directory, and the last
  step of the disk guard runs `git gc --prune=30.days.ago`.
* **D4:** a failing git, Podman, image or egress check refuses the daemon start. **D9:** the `bob.jsonl` shape was read
  from the Bob Shell 2.1.0 source (later confirmed by real runs in WP7.3).

### Phase 3: ledger and stage mode (committed `038c8f9e9c`)

* **WP3.1 to WP3.7:** `GitHubGateway` REST client, `DailyScheduler` and ingest, `Dispatcher` (rules 1 to 6) with
  `CommandConsumer` and `jchaosctl` write commands, `LedgerWatcher`, publication (`PublicationLoop`, `Publisher`,
  `LabelMirror`, `Templates`), `AlertEngine` and `AlertTick`, `DailyReportGenerator`, `BackupService`, stage integration
  and triple-layer refusal tests (watcher, dispatcher, gateway).
* **Decisions (2026-12-03):** priority `cpu-security` > `fix` > `review` > `release` > `triage` > `author`; an
  unparseable `dispatch_paused_until` counts as paused; `cancel` changes the database only; `PublicationLoop` is a
  reconciler with its own tick (the watcher stays pure database logic); the daily summary is posted right after each
  completed scan and the report for the previous UTC day by the first pass after 00:00 UTC.
* **Dependency scan (D6):** Trivy via `scripts/scan-deps.sh` at each phase gate. Migrated to **Quarkus 4.0.1**
  2026-12-03 (owner decision); 0 findings at every severity. The Quarkus 4 "no defined module name" build WARN is accepted.

### Phase 4: production pipeline (committed `df76528441`)

* **WP4.1 to WP4.7:** gateway write operations, prerequisite graph, triggers T2, T4, T5, T7, T8, T11, T12, T14 and
  `StateMachine`, `CiTracker` and Merge Gate G1 to G5, `ResultProcessor` and `Janitor`, `MergeTrain`,
  `ProductionPipelineTest` (6 scenarios: happy path, fix loop, prerequisites, flaky CI, CI timeout, cycle detection).

### Phase 5: release (committed `df76528441`)

* **WP5.2, WP5.3, WP5.5:** version bump (T13, `release-prep/*` PR, top train priority), `ReleaseOrchestrator` (T9,
  branch cut, release job, CI, annotated tag, report and failure issues), `ReleaseOrchestratorTest` (6 scenarios).
* **Decision (2026-12-03):** `release.sh` compares the quoted version on the first line of `java -version`, suffix after
  the first `-` or `+` dropped, exact match.

### Phase 6: recovery hardening (committed `df76528441`)

* **WP6.1 to WP6.4:** `RecoveryPass` (steps 1 to 7), database move-aside and rebuild from markers, GitHub reconciliation
  (one test per row of 3.4.4), graceful shutdown with `INTERRUPTED` requeue, daily backups (7 kept), `DiskGuard`,
  kill-and-restart e2e test (36 cases; found and fixed the merge-aftermath and release-report-order gaps).

### Phase 7: real agent assets (committed `bf3e68da39`, `30dcc8606e`)

* **WP7.1:** `Dockerfile.agent` on **Fedora minimal** (UBI lacks six `-devel` packages), build wrapper
  `scripts/build-agent-image.sh`, operator archives pinned in `docker/SHA256SUMS`. Current tag
  `jchaos-agent:2.1.0-20261210.1`.
* **WP7.2:** egress proxy (`jchaos/proxy/`, a small Python CONNECT allowlist proxy on a dual-homed container),
  `systemd/jchaosd.service` and `jchaos-proxy.service`, `docs/runbook.md`.
* **WP7.3:** real Bob signatures (invalid key: stderr `Error: Request Failed. Invalid or expired API key.`, exit 1,
  `BOB_UNAVAILABLE`; limits: stream `error` event then `result`, exit 0), proxy routing, skill loading confirmed.
  Everything the agent touches lives under `/workspace` (`jdk`, `job`, `ccache`, `skills`) because Bob blocks reads outside it.
* **WP7.4:** every job kind run by hand in the real image on real `openjdk/jdk` commits; all results schema-valid.
  Fixed an unreadable `/opt/jtreg`. Triage costs 0.25 to 0.37 Bobcoins, author and review 1.3 to 2.0.

## 2. Incomplete phases

### Phase 8: acceptance (operator-led)

Phase gate (13.7) applies at the end: build and `-Pe2e` green, acceptance criteria with named evidence, conformance and
security reviews, docs updated with owner approval. The owner runs every command; the agent has no sudo.

| WP | State | Notes |
|----|-------|-------|
| Pre-flight | Done | Service account `jchaos`, images and networks loaded, proxy unit running, `doctor` green |
| 8.1 Stage smoke (13.8) | **In progress** | Daemon running in stage mode (not enabled at boot). Steps 1 to 4 PASS: scan, 65 candidates and triage jobs, 16 verdicts checked, 32.72 Bobcoins total (avg 0.50, max 1.57). Step 5 (`kill -9`), 6 (pause/resume, expected FAIL by D1), 7 (`stage_blocked` and GitHub audit), 8 (daily report, key leak check) and 9 (settle the stage-mode open items, rows 22 to 25 of section 3) are open. The handoff block (new 5.17-style section) and findings are still to be written here |
| 8.2 Production prerequisites | Not started | Repository settings of `configuration-and-operations.md` 10.2, the GitHub experiments of rows 18 to 21 of section 3; owner sets rulesets and branch protection |
| 8.3 Scratch-fork rehearsal | Not started | Needs a scratch fork with seeded `master` and Actions, a second fine-grained token, a near-term `release.schedule`. Decide the three WP7.4 findings first |
| 8.4 Canary on `jiekang/jchaos` | Not started | `limits.max-containers=1`, `limits.max-open-prs=1` |
| 8.5 First scheduled release | Not started | Then close the remaining open questions of section 3 |

**Uncommitted working-tree changes from another task, not deployed** (listed so the WP8.1 handoff can mention them):
`ScanRetryScheduler` (retries a failed scan every 5 minutes), `GitHubAuthException` (HTTP 401 message),
`LedgerWatcher` (`last_watch_ok` written only after a completed cycle), plus edits to `daemon-design.md`,
`daily-scan.md`, `data-formats.md`, `observability.md`.

**WP8.1 findings** (full text in [`8.progress.md`](8.progress.md) section 5): D1 and D2 are daemon defects (see the
questions table), F1 to F10 are observations and runbook changes.

## 3. Open questions for the owner

| # | Phase | Question | Notes |
|---|-------|----------|-------|
| 1 | 8 (WP8.1) | Fix **D1**: `jchaosctl pause` is undone by the watcher within one cycle (`LedgerWatcher.checkControlIssue` uses one `dispatch_paused` key for label and command) | Blocks step 6. Proposed: keep the label's last observed state in its own key and act only on transitions. Needs a test, rebuild and redeploy |
| 2 | 8 (WP8.1) | Fix or document **D2**: false-positive `label_reverted` events when the watcher compares labels before the publication loop has mirrored them | End state is correct; check whether an alert rule counts the event |
| 3 | 8 (WP8.1) | Deploy the uncommitted `ScanRetryScheduler` and 401 changes before continuing the smoke? | One redeploy is better than two; decide together with D1 and D2 |
| 4 | 8 (WP8.1) | Host that does not suspend for the smoke, and what to do about missed cron fires (F4) | The host slept over a weekend; no scan ran on 12-12 and 12-13. `catchUpIfNeeded` runs only at start |
| 5 | 8 (WP8.1) | Token and key lifetime (F10) | Both expired within 3 days; keys are read only at start. Options: longer expiry, an alert, re-read on 401 |
| 6 | 8 (WP8.1) | Amend 13.8 step 2 and 3 text (Daily scan issue appears 5 s per new candidate after the scan; "except during a Bob outage") and the runbook (`start` vs `enable --now`, first start runs the first scan, `umask 077`, no recursive `chmod` of the home) | F1, F8, F9 |
| 7 | 8 (WP8.1) | Daily report for a day with no Daily scan issue is posted as its own issue (#48), the architecture says a comment (F5); `daily_stats` cost, tokens and turns are empty (F6) | Decide which behaviour is intended |
| 8 | 8 (WP8.1) | Triage verdict JDK-8397046 (a behaviour-neutral C2 cleanup) was ACCEPT | Worth a human look |
| 9 | 7 (WP7.4) | Tests that need multicast cannot run in the agent container (finding 3) | Options: accept `skipped` when the target fails the same on `base_sha`; give containers a multicast-capable network; let the author pick sandbox-safe targets. Decide before WP8.3 |
| 10 | 7 (WP7.4) | A commit-message finding cannot be fixed by a `fix` job, yet the reviewer rated it `major` (finding 4) | The daemon builds the squash message itself. Option: reviewer skill rates message findings `minor` |
| 11 | 7 (WP7.4) | Reviewer exits early on `REQUEST_CHANGES` without running tests (finding 5) | Accept in the skill text or require the build and tests. Any skill change needs a new image tag |
| 12 | 7 (WP7.1, WP7.2) | WP7.1 decisions 1 to 3 and 6 to 8 (base digest, wrapper, input names, package list) and WP7.2 decisions 2 to 6 (fixed subnet `10.89.77.0/24`, custom Python proxy instead of Squid, two allowlists, `%h` in the unit) | Not formally confirmed; in use since phase 8 started |
| 13 | 7 (WP7.3) | Do telemetry (gRPC), MCP and update-check traffic honour `HTTPS_PROXY` or fail quietly? Exact `Error:` text of a network failure | CONNECT routing to `api.us-east.bob.ibm.com` is verified (WP7.3) and all 65 triage jobs of the stage run worked with the default host list. Real error signatures are confirmed: invalid or expired key (stderr, exit 1), turn limit (`error` then `result`, exit 0) |
| 14 | 5, 8 | Confirm the `java -version` format against the real seeded tree | `release.sh` compares the quoted first-line version, suffix after the first `-` or `+` dropped. Confirmed on the 11.0.33 tree (`11.0.33-internal`: PASS; a wrong version gives `VERSION_MISMATCH`); repeat on the real seeded tree in WP8.3 or WP8.4. Also confirm that `DEFAULT_VERSION_UPDATE` and `DEFAULT_VERSION_DATE` are the only fields that change between releases there (the version-bump PR depends on it) |
| 15 | 3, 5 | Next release tag and date in the daily summary stay empty | `PublicationLoop` still passes `Optional.empty()`; phase 5 landed without filling them in. Decide whether to fill them from the release schedule |
| 16 | 6 | Review the WP6.1 to WP6.4 decisions; known limits: the dispatcher does not check `limits.min-free-gb`, `MergeTrain` never sets `MERGING`, the kill test is simulated in process (no kill inside a SQLite transaction or a git command), `DiskGuard` keeps the directory of a succeeded author or fix job whose result is not processed yet (not in the docs) | `verify -Pe2e` was not re-run for WP6.3 |
| 17 | 1, 8 | `MasterSeedCheck` (doctor check of `make/autoconf/version-numbers` and `.github/workflows/main.yml` on the base branch) is still a placeholder that reports `SKIPPED` | Belongs to WP8.2 |
| 18 | 8 (WP8.2) | CI gate workflow fit: does `OpenJDK GHA Sanity Checks` meet the gate needs? | The `push` trigger (every branch except `master` and `pr/*`) is verified on `master`. To confirm: `JDK_SUBMIT_FILTER` is unset; the platform set and runner minutes are acceptable; a fine-grained token with Actions read-only can list runs, jobs and job logs. The gate is strict (every job on every platform, no baseline tolerance, one full run per merge). Measure flakiness and cost on the first runs; if too high, restrict `JDK_SUBMIT_PLATFORMS` (the release applies the same condition) |
| 19 | 8 (WP8.2) | Release branch CI run: does pushing `release/<tag>-<short-sha>` at an existing `master` commit start a run whose `head_sha` equals `base_sha` and whose `head_branch` is the release branch? | Selectable with `GET /repos/{r}/actions/runs?head_sha=<sha>&event=push` plus a `head_branch` filter. If GitHub starts no run, the fallback is an empty commit on the release branch only, which changes `base_sha` and needs an exception to the "release branches are never updated" rule in `jobs-and-scheduling.md` 5.4. The CI lookup stays behind `ReleaseCiLocator` |
| 20 | 8 (WP8.2, WP8.4) | CI retrigger: does an empty commit pushed to a `backport/*` branch start a new run (its `concurrency` group cancels the superseded one), and does G1 carry-over work for the retrigger commit? | Watch how often `CI_UNRELATED` and CI-unavailable (T14) occur, whether `limits.max-ci-retriggers` (2) is right, and how to tell "CI never started" from "slow to start" within `ci.start-timeout` |
| 21 | 8 (WP8.2, WP8.1) | Human repair of `master` after a `verification_failed` release: do the rulesets allow the owner's bypass and the operator's own credential? | The human pushes the fix to `master`, creates a replacement `release/<tag>-*` branch, then runs `jchaosctl release-verify <tag> <branch>`. Verify once during the stage smoke or WP8.2, then drop this row |
| 22 | 8 (WP8.1) | Issue-creation rate limit | 45 issues in about 225 s at 5 s pacing, no secondary rate-limit response. Hundreds of candidates were not tested |
| 23 | 8 (WP8.1) | Triage cost at first-scan scale (`limits.max-triage-containers` = 2) | WP7.4: one checkout 617 MB (760 MB on disk), 73 s under a 12-CPU build, `.git` 9.5 MB, a triage run 17 to 28 s. Stage: the first scan of 45 commits finished in about 43 minutes including a retry. Hundreds of commits were not reached; no sparse checkout needed so far. Owner to report `du -sh /var/jchaos/jobs /var/jchaos/workspaces /var/jchaos` |
| 24 | 8 (WP8.1, WP8.3) | Tune the Bob caps `bob.max-turns.<kind>` and `bob.max-cost.<kind>` | Triage: 65 jobs, 32.72 Bobcoins, average 0.50, maximum 1.57 of 5, no limit hit: keep 5 and 60. `stats.session_costs` is in Bobcoins. Author, review and fix caps are not exercised in stage; WP7.4 runs reached at most 33 tool calls and 1.99 Bobcoins on one-line changes. Review timeout (60 min) fits: a full review took 27 min, an early-exit review 20 s. Keep the defaults until larger backports run. There is deliberately no global spend cap, so cost per job and per day must be watched |
| 25 | 8 | Host sizing, disk and retention | If the host shows memory pressure with several concurrent builds, lower `limits.max-containers` to 2 first. Watch disk use to decide whether `retention.failed-worktree` (3 days) must be shortened for the 250 GB disk |

## 4. How to build and verify

```
cd jchaos/daemon && ./mvnw -B -ntp verify          # add -Pe2e for the rootless Podman scenarios
```

* Run from `jchaos/daemon/` (the wrapper lives there). Last result (2026-12-04, end of phase 6): **BUILD SUCCESS, 1055
  tests with `verify`, 1103 with `verify -Pe2e`**, 0 failures. Phase 7 changed no Java code.
* The JSON console logs flood the terminal: redirect to `/tmp/build.log` and
  `grep -E "Tests run:|BUILD|ERROR" /tmp/build.log | grep -v '^{'`.
* The compiler runs with `-Xlint:all,-classfile -Werror`: a new warning fails the build. The `jansi` and `Unsafe` WARN
  lines of the Maven JVM, the Quarkus `argLine` note and the "no defined module name" WARN are not from the project.
* Toolchain seen: Java 25.0.5, Maven 3.9.11 (wrapper), Podman 5.8.9, git 2.56.1.
* Tests that read the docs (`EventCatalogueTest`) need the working directory `jchaos/daemon/`. If you add an event type
  or sync key, **add it to the document first** (with the owner's approval), then to the code.
* Dependency scan: after `verify`, run `jchaos/scripts/scan-deps.sh` (Trivy over `target/quarkus-app`, exit 1 on HIGH or
  CRITICAL). `TRIVY_OFFLINE=1` reuses the databases in `~/.cache/trivy`. Scan the agent and proxy images with
  `trivy image` before deployment.

## 5. Pinned versions

Quarkus is pinned to the latest **stable** platform release, as the security rules require. Re-check versions before each phase.

| Item | Version |
|------|---------|
| Quarkus platform | 4.0.1 (test artifact is `quarkus-junit`) |
| Maven wrapper | 3.9.11 (`distributionSha256Sum` set) |
| sqlite-jdbc / flyway-core | 3.54.1.0 / 13.13.0 (SQLite support is in core) |
| json-schema-validator | 3.0.9 |
| assertj / wiremock / awaitility | 3.27.7 / 3.13.2 / 4.4.0 (4.x of assertj and wiremock are not stable) |
| compiler / surefire / resources / build-helper / enforcer plugins | 3.16.0 / 3.6.1 / 3.5.0 / 3.9.0 / 3.7.0 |

## 6. Code map (`jchaos/daemon/src/main/java/jchaos/`)

Rules (13.1.1): GitHub only through `GitHubGateway`, SQLite only through `StateStore`, `git` and `podman` only through
`ProcessRunner`, every external call has an explicit timeout, inject `java.time.Clock` and never call `Instant.now()`.
Intent-first for every external side effect: look up the object, record `intent`, make the call, record `intent_done`.

| Package | Contents |
|---------|----------|
| `config` | `JchaosConfig`, `JchaosConfigValidator`, `Mode`, `ReleaseScheduleEntry`, `Secrets`, `EnvSecrets`, `PrivateFiles` |
| `model` | `JobKind`, `JobState`, `CandidateStatus`, `TriageVerdict`, `Ulid` |
| `store` | `StateStore` contracts and records, `SqliteStateStore`, `ReadOnlyState`, `EventTypes`, `SyncKeys`, `Intent`; schema `db/migration/V1__schema.sql` |
| `git` | `ProcessRunner`, `GitCommand`, `GitMirrorManager`, `IntakeRepository`, `SafeDelete`, `MirrorLock` |
| `podman` | `PodmanClient`, `CliPodmanClient`, `ContainerSpec` |
| `supervisor` | `ContainerSupervisor`, `UntrustedFiles`, `classify/` (`BobOutcomeClassifier`) |
| `github` | `DefaultGitHubGateway`, `Markers`, `Labels`, snapshots |
| `scan` | `DailyScheduler`, `ScanRetryScheduler` (uncommitted) |
| `publish` | `PublicationLoop`, `Publisher`, `LabelMirror`, `Templates`, `TextSanitizer` |
| `watch` | `LedgerWatcher`, `StateMachine`, `triggers/` (T2, T4, T5, T7, T8, T11, T12, T14), `prereq/` |
| `gate` | `CiTracker`, `MergeGate` (G1 to G5), `train/MergeTrain` |
| `pr` | `ResultProcessor`, `Janitor` |
| `release` | `Schedule`, `ReleaseOrchestrator`, `bump/` (`VersionBumpService`, T13) |
| `result` | `JobContract` (schema validation), `ResultChecker`, `JobInput`, `JobResult` |
| `ops` | `DaemonLifecycle`, `CommandConsumer`, `DiskGuard`, `AlertEngine`, `AlertTick`, `DailyReportGenerator`, `BackupService`, `LogRetention`, `InstanceLock`, redaction, `DoctorCheck` implementations |
| `cli` | `JchaosCommand` (`@TopCommand`), `status`, `doctor`, `pause`, `resume`, `scan-now`, `cancel`, `gc` |
| `dispatch` | `DispatchRules`, `Dispatcher`, `LaunchPlanner` |
| `recovery` | `RecoveryPass`, `DatabaseRecovery`, `reconcile/` (`GitHubReconciler`) |

Outside the Maven module: `jchaos/scripts/` (`release.sh`, `agent-entrypoint.sh`, `build-agent-image.sh`,
`scan-deps.sh`), `jchaos/docker/` (`Dockerfile.agent`, `Dockerfile.stub`, prompts), `jchaos/proxy/`, `jchaos/systemd/`,
`jchaos/skills/` (agent skills and the job and result JSON schemas).

## 7. Gotchas

* Plain `SmallRyeConfigBuilder` in unit tests needs `.withConverter(Duration.class, 100, new io.quarkus.runtime.configuration.DurationConverter())`.
* The production jar needs `JCHAOS_HOME` (with a `jchaos.properties` that sets `jchaos.image.tag`), both keys for the
  daemon, and `-Duser.timezone=UTC`. Try it with a throwaway home; `status` and `doctor` need no keys. A background
  daemon ends when its shell command ends: start and stop it inside one command.
* `quarkus-picocli` needs one `@TopCommand`; `@QuarkusMainTest` runs the real entry point.
* A `${JCHAOS_HOME}` in a `%prod` property read while packaging fails `verify` (`SRCFG00011`): give it a default.
* A `LoggingFilter` must format first, then `setMessage(text, FormatStyle.NO_FORMAT)`; `getFormattedMessage()` is deprecated.
* `-Xlint:try` fails on an unused try-with-resources variable. AssertJ `assertThat(store.write(...))` is ambiguous: use a typed helper.
* `ResultSet.wasNull()` must be called right after the column read.
* `json-schema-validator` 3.0.9 needs an absolute IRI as schema `$id` (`JobContract` rewrites it in memory).
* `ProcessBuilder` resolves a bare command with the parent's `PATH`; `DefaultProcessRunner` resolves it in the child's.
* Plain git run on the host inside an agent workspace executes the agent's planted `core.fsmonitor`: the daemon never does that.
* The file tool refuses to write a `.gitignore`; use the shell.
* Never `chmod -R` the service account's home: it broke the rootless Podman storage once.
* An existing `jchaos-agent:stub` image can be stale; rebuild with `podman build -q -f docker/Dockerfile.stub -t jchaos-agent:stub .` from `jchaos/`.

## 8. Documents map

* `jchaos/docs/architecture.md` and `jchaos/docs/architecture/*.md`: the contract. Section numbers in code comments refer
  to them (3.x daemon design, 4.x state model, 5.x jobs, 7.x containers, 8.x PR lifecycle, 9 git, 10 config and
  operations, 11 security, 12 observability, 14 data formats).
* `jchaos/docs/implementation.md`: package layout (13.1.1), rules for workers (13.5), WP catalogue (13.6), phase gates (13.7), stage smoke (13.8).
* `jchaos/docs/runbook.md`: operator setup and operation.
* `jchaos/8.progress.md`: working notes of the phase 8 task.
