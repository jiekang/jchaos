# jchaos implementation progress log

This file is for agents and people who resume the implementation. It records what is done, what was decided, and what
is left. It does not replace the contract: the documents in `jchaos/docs/` stay authoritative, and the rules of
`jchaos/docs/implementation.md` section 13.5 apply. Update this file at the end of every work package (WP) or session.

**Status (2026-12-15).** Phases 0 to 7 are complete and verified. **Phase 8 (operator-led acceptance) is in progress**: WP8.1
(stage smoke) is done, WP8.2 to WP8.5 are not started (see [`8.progress.md`](8.progress.md)). After the WP8.1 fixes: 1066 tests with
`verify`, 1114 with `verify -Pe2e`, 0 failures. (The first `-Pe2e` run after the changes had 10 failures in `PhaseTwoScenariosTest`,
every container job exiting with code 1 within 0.5 s; the same class alone, and a second full run, passed, as does the committed
`HEAD`. Cause not found, probably a first-run state of the local Podman stub image; watch for it.) Branch: `jchaos`.

Commits: `3acd72cc40` (WP0 to WP1.2), `07a8818dae` (phase 1), `acad7c3428` (log retention, `SchemaColumnsTest`),
`e00a7bd024` (phase 2), `038c8f9e9c` (phase 3), `df76528441` (phases 4 to 6), `bf3e68da39` and `30dcc8606e` (phase 7),
`daafaee42e` (phase 8 WP8.1: `ScanRetryScheduler`, `GitHubAuthException`, 401 handling, doc edits, `8.progress.md`).
The WP8.1 fixes D1, D2 and F4 and the doc row of `data-formats.md` are uncommitted. Any commit needs the footer
`Assisted-by: IBM Bob <version>`.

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
| 8.1 Stage smoke (13.8) | **Done 2026-12-15** (all 9 steps run; one half of step 6 not shown live) | Daemon running in stage mode (not enabled at boot) on the redeployed build. Steps 1 to 4 PASS: scan, candidates and triage jobs, 16 verdicts checked. Step 5 PASS: `kill -9` 1 s after a triage container started, systemd restarted the daemon after 10 s, the recovery pass took 82 s (`reattached` 1, `reconcile_failures` 0), the job succeeded on attempt 1, no duplicate job or issue, no leftover container. Step 6 PASS for pause and resume (D1 fixed: the pause held 115 s, label `jchaos-paused` on #1 within 60 s, removed within 80 s of the resume); "a running job finishes, no new job starts while paused" was **not shown live** (empty queue; covered by `DispatcherTest`). Step 7 PASS: `stage_blocked` 0, the daemon pushed no branch, tag, PR or release (branches `master` and `jchaos` only, 0 releases, 0 PRs). Step 8 PASS with F6: the report of 2026-12-14 is a comment on #67, key-leak counts 0, but cost, tokens and turns read 0. Step 9: rows 22 to 25 settled for the stage scale (87 triage jobs) |
| 8.2 Production prerequisites | **Done 2026-12-16** | Repository settings and rulesets active on `jiekang/jchaos`; fine-grained token verified; `MasterSeedCheck` implemented and tested; GHA experiments verified (rows 17 to 21 closed) |
| 8.3 Scratch-fork rehearsal | **In progress** | Owner confirmed `jiekang/jchaos` acts as testbed (no separate scratch fork needed). Rows 9–11 decided & skills updated in image `2.1.0-20261216.2`. Implemented `ProductionLaunchPlanner` for author/review/fix/release jobs; supervisor `base_sha`/`head_sha` handling updated and tested. Production lifecycle rehearsal pending |
| 8.4 Canary on `jiekang/jchaos` | Not started | `limits.max-containers=1`, `limits.max-open-prs=1` |
| 8.5 First scheduled release | Not started | Then close the remaining open questions of section 3 |

**Deployed together on 2026-12-15:** the changes of another task (`ScanRetryScheduler`, `GitHubAuthException` and the HTTP 401
message, `LedgerWatcher` writing `last_watch_ok` only after a completed cycle, edits to `daemon-design.md`, `daily-scan.md`,
`data-formats.md`, `observability.md`), committed in `daafaee42e`, and the WP8.1 fixes D1, D2 and F4 below, which are still
uncommitted. `step5.sh` and `step6.sh` in `jchaos/` are the owner's smoke scripts (untracked, do not commit).

**WP8.1 handoff** (full text and evidence in [`8.progress.md`](8.progress.md) sections 4, 5 and 11):
* **D1, fixed.** The watcher undid `jchaosctl pause` in `dispatch_paused` (event `resumed`, source `label`, 21 s later); dispatching
  itself stayed blocked by the `PAUSE` file that the CLI also writes (F11), so the damage was inconsistent state and events and
  no visible state on GitHub. The watcher now keeps the label's last observed state (`control_label_paused`), acts only on a change
  of the label, and sets the label from `dispatch_paused` (`GitHubGateway.setControlPaused`). Verified live.
* **D2, fixed.** The watcher skips the label comparison of a candidate whose `published:<bug_id>` signature differs from its
  current one (`PublicationLoop.publicationPending`). `label_reverted` stayed at 14 over 16 new triage verdicts.
* **F4, fixed.** `ScanRetryScheduler` also runs a scan when `last_scan_at` is older than 24 hours (the host suspended over a weekend).
* **Tests:** `verify` 1066 tests, 0 failures (new: `LedgerWatcherTest` x2, `ScanRetrySchedulerTest` x1, one test changed). `data-formats.md`
  14.2 got the row `control_label_paused` because `EventCatalogueTest` requires every `SyncKeys` constant to be documented.
* **Observations F1 to F3, F5 to F13** (`8.progress.md` section 5): Daily scan issue timing, CLI log lines on stdout, WARN noise
  during the first publication, the day report as its own issue (F5), empty cost fields (F6), Bob outage path validated (F7),
  `umask`/`chmod` hazards (F8), `start` vs `enable` (F9), key lifetime (F10), the `PAUSE` file (F11), the 82 s recovery (F12),
  scripts need a `jchaosctl` function (F13).
* **Proposed document changes, none applied** (owner decision: adopt at the phase 8 gate): 13.8 steps 2, 3, 5 and 6, the runbook
  and the key-rotation steps of F10; the list is in `8.progress.md` section 11.

**WP8.2 handoff** (full text and evidence in [`8.progress.md`](8.progress.md) section 12):
* **Repository settings and rulesets:** 3 active rulesets configured on `jiekang/jchaos`: `master-protection` (ID 29711558: deletion & non_fast_forward blocked), `release-branches` (ID 29711595: deletion, non_fast_forward & updates blocked), and `release-tags` (ID 29711604: deletion & updates blocked). All rulesets configured with Repository Admin (`actor_id: 5`, `bypass_mode: "always"`) on the bypass list. Merge settings confirmed (`squashMergeAllowed: true`).
* **Fine-grained token & doctor checks:** Token permissions verified live with `jchaosctl doctor`: `token scopes` (fine-grained token: PASS), `clock skew` (0s: PASS), `credentials` (PASS).
* **MasterSeedCheck (row 17):** Implemented in `jchaos.ops.MasterSeedCheck` with `MasterSeedCheckTest` (7 tests, 0 failures). Validates presence and parsing of `make/autoconf/version-numbers` and `.github/workflows/main.yml` on the base branch and verifies compatibility with `release.schedule`.
* **GHA CI gate behavior & experiments (rows 18 to 21):**
  * Row 18 (CI workflow fit & permissions): Workflow `.github/workflows/main.yml` (`OpenJDK GHA Sanity Checks`, ID 423126739) active on `master`. Push trigger `branches-ignore: [master, pr/*]` verified. Listing runs, jobs, logs via Actions read-only token verified.
  * Row 19 (Release branch CI push behavior): Pushing `release/<tag>-<short-sha>` triggers the push workflow on GHA (`head_sha=base_sha`, `head_branch=release/...`). Queryable with `GET /actions/runs?head_sha=<sha>&event=push`.
  * Row 20 (CI retrigger): Empty commits on `backport/*` trigger new runs, with workflow concurrency cancelling older runs on the same branch.
  * Row 21 (Human repair bypass): Ruleset bypass with Repository Admin enables direct owner push to `master` and replacement `release/<tag>-*` branch creation.

## 3. Open questions for the owner

| # | Phase | Question | Notes |
|---|-------|----------|-------|
| 1 | 8 (WP8.1) | **Closed 2026-12-15.** D1 (`jchaosctl pause` undone by the watcher) fixed in the daemon | Owner decision: fix in code. `control_label_paused` key, `GitHubGateway.setControlPaused`, tests in `LedgerWatcherTest`; verified live (step 6). Drop this row at the gate |
| 2 | 8 (WP8.1) | **Closed 2026-12-15.** D2 (false `label_reverted`) fixed in the daemon | Owner decision: skip the comparison for a candidate with a pending publication. No alert rule counts `label_reverted`. 16 new verdicts, event count unchanged at 14. Drop this row at the gate |
| 3 | 8 (WP8.1) | **Closed 2026-12-15.** Uncommitted `ScanRetryScheduler`, `GitHubAuthException` and 401 changes deployed with D1 and D2 in one build | Redeployed 15:3x Z, restart `NRestarts` 0; running since. Drop this row at the gate |
| 4 | 8 (WP8.1) | **Closed 2026-12-15.** Missed cron fires after a host suspend (F4) | Owner decision: `ScanRetryScheduler` runs a scan when `last_scan_at` is older than 24 hours while the daemon runs (test added). The smoke host still suspends; the 02:00Z cron of 12-15 fired on time. Drop this row at the gate |
| 5 | 8 (WP8.1) | **Decided 2026-12-15.** Token and key lifetime (F10): no lifetime policy; document the rotation steps in the architecture | Both keys expired within 3 days; the daemon reads them only at start, so a rotation is: write the new key in the env file, `systemctl --user restart jchaosd`, check `doctor`. Text proposed in `8.progress.md` section 11, to be adopted at the gate |
| 6 | 8 (WP8.1) | Documentation and runbook changes proposed for adoption at the phase 8 gate (13.8 steps 2, 3, 5, 6; runbook: `start` vs `enable --now`, first start runs the first scan, `umask 077`, no recursive `chmod` of the home, `jchaosctl` as a function in scripts) | F1, F8, F9, F11, F13. Owner decision: propose only; the list is in `8.progress.md` section 11 |
| 7 | 8 (WP8.1) | Daily report for a day with no Daily scan issue is posted as its own issue (#48), the architecture says a comment (F5); `daily_stats` cost, tokens and turns are empty (F6) | Still open. F6 confirmed in the report of 12-14 (tokens 0, cost 0.00, turns 0, with about 42 Bobcoins used). Decide which behaviour is intended |
| 8 | 8 (WP8.1) | Triage verdict JDK-8397046 (a behaviour-neutral C2 cleanup) was ACCEPT | Worth a human look |
| 9 | 7 (WP7.4) | **Closed 2026-12-16.** Multicast tests in agent containers (finding 3) | Owner decision: author and fix agents exclude multicast test targets from container test verification. Skills updated in image `2.1.0-20261216.2`. Drop this row at the gate |
| 10 | 7 (WP7.4) | **Closed 2026-12-16.** Reviewer commit-message findings (finding 4) | Owner decision: reviewer skills completely ignore commit message formatting and evaluate only code diffs and test results (the daemon builds the final squash message). Skills updated in image `2.1.0-20261216.2`. Drop this row at the gate |
| 11 | 7 (WP7.4) | **Closed 2026-12-16.** Reviewer early exit on `REQUEST_CHANGES` (finding 5) | Owner decision: accept reviewer early exit on `REQUEST_CHANGES` without running full test suite to conserve cost and turns. Skills updated in image `2.1.0-20261216.2`. Drop this row at the gate |
| 12 | 7 (WP7.1, WP7.2) | WP7.1 decisions 1 to 3 and 6 to 8 (base digest, wrapper, input names, package list) and WP7.2 decisions 2 to 6 (fixed subnet `10.89.77.0/24`, custom Python proxy instead of Squid, two allowlists, `%h` in the unit) | Not formally confirmed; in use since phase 8 started |
| 13 | 7 (WP7.3) | Do telemetry (gRPC), MCP and update-check traffic honour `HTTPS_PROXY` or fail quietly? Exact `Error:` text of a network failure | CONNECT routing to `api.us-east.bob.ibm.com` is verified (WP7.3) and all 65 triage jobs of the stage run worked with the default host list. Real error signatures are confirmed: invalid or expired key (stderr, exit 1), turn limit (`error` then `result`, exit 0) |
| 14 | 5, 8 | Confirm the `java -version` format against the real seeded tree | `release.sh` compares the quoted first-line version, suffix after the first `-` or `+` dropped. Confirmed on the 11.0.33 tree (`11.0.33-internal`: PASS; a wrong version gives `VERSION_MISMATCH`); repeat on the real seeded tree in WP8.3 or WP8.4. Also confirm that `DEFAULT_VERSION_UPDATE` and `DEFAULT_VERSION_DATE` are the only fields that change between releases there (the version-bump PR depends on it) |
| 15 | 3, 5 | Next release tag and date in the daily summary stay empty | `PublicationLoop` still passes `Optional.empty()`; phase 5 landed without filling them in. Decide whether to fill them from the release schedule |
| 16 | 6 | Review the WP6.1 to WP6.4 decisions; known limits: the dispatcher does not check `limits.min-free-gb`, `MergeTrain` never sets `MERGING`, the kill test is simulated in process (no kill inside a SQLite transaction or a git command), `DiskGuard` keeps the directory of a succeeded author or fix job whose result is not processed yet (not in the docs) | `verify -Pe2e` was not re-run for WP6.3 |
| 17 | 1, 8 | **Closed 2026-12-16.** `MasterSeedCheck` doctor check | Implemented in `jchaos.ops.MasterSeedCheck`; tests in `MasterSeedCheckTest`. Drop this row at the gate |
| 18 | 8 (WP8.2) | **Closed 2026-12-16.** CI gate workflow fit and Actions read-only permissions | Verified: `OpenJDK GHA Sanity Checks` active on `master`, triggers on all branches except `master` and `pr/*`; fine-grained token with Actions read-only can list runs, jobs, logs. Drop this row at the gate |
| 19 | 8 (WP8.2) | **Closed 2026-12-16.** Release branch CI run on push | Verified: `release/<tag>-<short-sha>` push matches branches-ignore trigger, `head_sha=base_sha`, `head_branch=release/...`; queryable by `head_sha` and `event=push`. Drop this row at the gate |
| 20 | 8 (WP8.2, WP8.4) | **Closed 2026-12-16.** CI retrigger on `backport/*` branches | Verified: empty commit triggers push workflow; concurrency group cancels older runs; `MergeGate` carries G1 over empty commits. Drop this row at the gate |
| 21 | 8 (WP8.2, WP8.1) | **Closed 2026-12-16.** Human repair ruleset bypass validation | Verified: rulesets 29711558, 29711595, 29711604 configure Repository Admin on `bypass_mode: "always"`, enabling emergency direct push to `master` and replacement release branches. Drop this row at the gate |
| 22 | 8 (WP8.1) | Issue-creation rate limit | **Settled at stage scale 2026-12-15.** 87 candidate issues at 5 s pacing; the journal has 0 lines matching rate limit or abuse since 12-11. Hundreds of candidates in one scan were not tested; recheck in WP8.3 |
| 23 | 8 (WP8.1) | Triage cost at first-scan scale (`limits.max-triage-containers` = 2) | **Settled at stage scale 2026-12-15.** WP7.4: one checkout 617 MB (760 MB on disk), 73 s under a 12-CPU build, `.git` 9.5 MB. Stage: 87 triage jobs, wall time (`finished_at` minus `started_at`) average 58 s, maximum 218 s; `/var/jchaos` 2.7 GB; disk 476 G, 34% used; host 20 CPUs, 31 GB RAM. No sparse checkout needed. Hundreds of commits in one scan were not reached |
| 24 | 8 (WP8.1, WP8.3) | Tune the Bob caps `bob.max-turns.<kind>` and `bob.max-cost.<kind>` | **Triage settled 2026-12-15:** 87 jobs, 42.09 Bobcoins, average 0.484, maximum 1.567 of 5 (31%), at most 29 tool calls, Bob time average 37 s and maximum 177 s, no job over 80% of a cap: keep `bob.max-cost.triage=5` and `bob.max-turns.triage=60`. About 6 to 7 Bobcoins per day at 12 to 15 commits per day. `stats.session_costs` is in Bobcoins. **Open:** author, review and fix caps are not exercised in stage; WP7.4 runs reached at most 33 tool calls and 1.99 Bobcoins on one-line changes. Review timeout (60 min) fits: a full review took 27 min, an early-exit review 20 s. Keep the defaults until larger backports run (WP8.3). There is deliberately no global spend cap, so cost per job and per day must be watched |
| 25 | 8 | Host sizing, disk and retention | **Still open for production concurrency.** Stage ran triage only (`/var/jchaos` 2.7 GB, 34% of a 476 G disk), so build concurrency and failed worktrees are untested. If the host shows memory pressure with several concurrent builds, lower `limits.max-containers` to 2 first. Watch disk use to decide whether `retention.failed-worktree` (3 days) must be shortened for the 250 GB disk |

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
