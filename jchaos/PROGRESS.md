# jchaos implementation progress log

> **Design gate closed (2026-11-23).** The owner closed the gate after the review of section 5.3 and asked for the rest
> of phase 1. **Phase 1 is complete and committed** (WP1.1 to WP1.6, plus early-start items WP5.1 and WP5.4): see
> section 1, handoff notes of section 5.4 and gate record of section 5.6. **Phase 2 (WP2.1 to WP2.7) is complete
> and committed** (`e00a7bd024`). **Phase 3 (WP3.1 to WP3.7) is complete and committed** (`038c8f9e9c`).
> **Phase 4 (WP4.1 to WP4.7) is complete and verified** (section 5.13). **Phase 5 (WP5.1 to WP5.5) is complete and verified** (section 5.14).
> All acceptance criteria pass both in-process (967 tests) and rootless Podman e2e (979 tests with `-Pe2e`).
> **Phase 6 is complete and verified** (section 5.15): WP6.1 to WP6.4 are done (1055 tests with `verify`, 1103 with `-Pe2e`).
> **Phase 7 is done** (section 5.16): WP7.1 (real agent image built on Fedora minimal base), WP7.2 (egress proxy verified on rootless Podman), WP7.3 (real Bob signatures, proxy routing, and skill loading verified with real `BOB_API_KEY`) and WP7.4 (every job kind run by hand in the real image on real `openjdk/jdk` commits: all results schema-valid, one image bug fixed, three owner decisions open) are in. **Phase 8 (operator-led acceptance)** is next.


This file is for agents and people who resume the implementation. It records what is done, what was decided, and what
to do next. It does not replace the contract: the documents in `jchaos/docs/` stay authoritative, and the rules of
`jchaos/docs/implementation.md` section 13.5 apply. Update this file at the end of every work package (WP) or session.

Last updated: 2026-12-10 (Phase 6 complete; Phase 7 WP7.1 to WP7.4 done and verified against real rootless Podman, the real agent image, and a real Bob API key; Phase 8 next). Branch: `jchaos`. Commits made:
`3acd72cc40` (WP0 to WP1.2), `07a8818dae` (phase 1: WP1.3 to WP1.6, WP5.1, WP5.4, security fixes), `acad7c3428`
(log retention, `SchemaColumnsTest`), `e00a7bd024` (Phase 2: WP2.1 to WP2.7), `038c8f9e9c` (Phase 3: WP3.1 to WP3.7). Any further commit needs the footer `Assisted-by: IBM Bob <version>`.

## 1. Where we are

| Phase | WP | State |
|-------|----|-------|
| 0 | Prepare (toolchain, repo check) | Done |
| 1 | 1.1 Maven module, config, `Markers`, `Clock` | Done, tested |
| 1 | 1.2 Contract freeze (interfaces and records) | Done, tested. Design gate **closed 2026-11-23** |
| 1 | 1.3 `StateStore` implementation, Flyway `V1__schema.sql` | Done, tested |
| 1 | 1.4 `ProcessRunner` implementation and fake-executable harness | Done, tested |
| 1 | 1.5 `result.json` / `job.json` validators | Done, tested |
| 1 | 1.6 Lifecycle, lock file, `jchaosctl` skeleton, `Secrets` implementation, picocli top command, log redaction | Done, tested, verified on the packaged jar (section 5.4) |
| 1 | WP5.1 schedule due rule, WP5.4 `release.sh` (early-start items) | Done, tested |
| 2 | 2.7 `GitCommand`, intake repository, hostile-worktree tests, git version check | Done, tested (5.5, 5.8) |
| 2 | 2.1 `GitMirrorManager` | Done, tested (5.7) |
| 2 | 2.2 `CliPodmanClient`, `ContainerSpec` validation | Done, tested (5.7) |
| 2 | 2.3 stub agent image, `agent-entrypoint.sh`, prompts | Done, tested, smoke-tested with real Podman (5.8) |
| 2 | 2.4 `BobOutcomeClassifier` | Done, tested against fixtures of the `bob.jsonl` shape (5.8 item 7, D9) |
| 2 | 2.5 `ContainerSupervisor` (launch, tick, reap, retry, sweep) | Done, tested (5.8) |
| 2 | 2.6 e2e profile with real rootless Podman | Done: 11 scenarios green with `-Pe2e` (5.8) |
| 3 | 3.1 `GitHubGateway` core REST client, doctor checks, ref allowlist, token redaction | Done, tested |
| 3 | 3.2 `DailyScheduler` and ingest, upstream scan, JBS ID parsing, duplicate detection | Done, tested |
| 3 | 3.3 `Dispatcher` rules 1-6, dispatch loop, `CommandConsumer`, `jchaosctl` write commands | Done, tested (5.10) |
| 3 | 3.4 `LedgerWatcher`, watch cycle, watermark, T1 evaluation, label revert, heartbeat | Done, tested |
| 3 | 3.5 Publication, text templates, alert rules engine, daily report, label mirror | Done, tested (5.11) |
| 3 | 3.6 Stage integration & independent triple-layer refusal tests (Watcher, Dispatcher, Gateway) | Done, tested (5.12) |
| 3 | 3.7 Daemon wiring of publication (`PublicationLoop`, `AlertTick`) | Done, tested (5.12 item 5) |
| 4 | 4.1 `GitHubGateway` write operations (branch, push, PR, review, merge, Actions runs/jobs/logs) | Done, tested (5.13) |
| 4 | 4.2 Prerequisite graph (`watch/prereq/`), cycle/depth validation, auto-discovery, cascade | Done, tested (5.13) |
| 4 | 4.3 Triggers T2, T4, T5, T7, T8, T11, T12, T14 as pure functions, `StateMachine` | Done, tested (5.13) |
| 4 | 4.4 CI tracking & Merge Gate G1-G5, carry-over, retrigger timers | Done, tested (5.13) |
| 4 | 4.5 Result processing (`pr/ResultProcessor`), author push, fix handling, `CANNOT_BACKPORT`, janitor | Done, tested (5.13) |
| 4 | 4.6 Merge train (`gate/train/MergeTrain`), queue order, update-branch, squash merge | Done, tested (5.13) |
| 4 | 4.7 Production integration & e2e (`ProductionPipelineTest`, 6 scenarios) | Done, tested (5.13) |
| 5 | 5.2 Version bump (`release/bump/`), T13, `release-prep/*` branch & PR, top train priority | Done, tested (5.14) |
| 5 | 5.3 Release orchestrator (`release/ReleaseOrchestrator`), T9, branch cut, CI, tag, release issues | Done, tested (5.14) |
| 5 | 5.5 Release e2e (`ReleaseOrchestratorTest`, 6 scenarios) | Done, tested (5.14) |
| 6 | 6.1 Recovery pass steps 1 to 5 and 7 (`recovery/`), DB rebuild, lease restore, orphan sweep | Done, tested (5.15) |
| 6 | 6.2 GitHub reconciliation (`recovery/reconcile/`), one test per row of 3.4.4 | Done, tested (5.15) |
| 6 | 6.3 Graceful shutdown, daily backups, disk guard collection | Done, tested (5.15) |
| 6 | 6.4 Kill-and-restart test | Done, tested (5.15) |
| 7 | 7.1 `Dockerfile.agent`, build wrapper `scripts/build-agent-image.sh`, `.gitignore` entries | Done, real agent image built with Fedora minimal base, Boot JDK 11, jtreg, ccache; current tag `jchaos-agent:2.1.0-20261210.1` (5.16) |
| 7 | 7.2 Egress proxy (`proxy/`), `systemd/jchaosd.service` and `jchaos-proxy.service`, `docs/runbook.md` | Done, verified with real rootless Podman and the real agent image (5.16) |
| 7 | 7.3 Capture real Bob signatures and 7.4 skill validation on real fixtures | Done: WP7.3 (real Bob signatures, proxy CONNECT routing, skill loading verified); WP7.4 (all five job kinds run in the real image, 5.16) |
| 8 | Phase 8: Acceptance (operator-led, WP8.1 to WP8.5) | Pending |

The owner's instructions were "close the design gate and continue implementation of all remaining phase 1 steps", then
"begin implementation of phase 2" and "carry on with phase 2; I will review everything at the end of the phase; make
decisions as you see fit but record them for my review". The decisions are in 5.7 and 5.8.

## 2. How to build and verify

```
cd jchaos/daemon && ./mvnw -B -ntp verify
```

* Run it from `jchaos/daemon/`. The wrapper lives there, so the doc's `./mvnw -f jchaos/daemon/pom.xml` form does not
  apply.
* Last result (2026-12-04, after WP6.4, end of Phase 6): **BUILD SUCCESS, 1055 tests** (`verify`) and **1103 tests with `verify -Pe2e`** (36 of them in `KillAndRestartE2eTest`), 0 failures.
* Earlier result (2026-12-03, after WP6.2): **BUILD SUCCESS, 1020 tests** (`verify`), 0 failures, no compiler warning (WP6.2 added 28: 27 in `GitHubReconcilerTest` + 1 in `RecoveryPassTest`; the clean-start test also asserts `reconcile_actions` and `reconcile_failures`). `verify -Pe2e` also green: **1032 tests**.
* Earlier result (2026-12-03, after WP6.1): **BUILD SUCCESS, 992 tests**, 0 failures, no compiler warning (WP6.1 added 25: 12 + 3 + 9 + 1). `-Pe2e` not re-run since Phase 5 (979 then).
* Earlier result (2026-12-03, after Phase 4 & Phase 5): **BUILD SUCCESS, 967 tests; 979 with `-Pe2e`**, 0 failures, no compiler warning.
* Earlier result (2026-12-02, after WP3.6): **BUILD SUCCESS, 867 tests; 879 with `-Pe2e`**, 0 failures, no compiler warning
  (WP3.6 added 17 in-process tests, 1 e2e test and 1 `StubBobTest` case on top of the figures below).
* Earlier result (2026-12-02, after WP3.3): **BUILD SUCCESS, 791 tests, 0 failures, no compiler warning** (the whole module,
  WP3.1 and WP3.2 included; WP3.3 added 135: 46 + 24 + 20 + 28 + 13 in the five new classes of 5.10, +3 in `JchaosctlTest`, +1 in `ApplicationBootTest`). The only
  Maven `[WARNING]` is the Quarkus extension's note that the surefire `argLine` lacks `@{argLine}` (the pom, not touched by
  WP3.3). Before that (2026-11-27): 288 tests. The
  `verify` run also packages the Quarkus app, so a failing `%prod` configuration fails the build.
* The JSON console logs flood the terminal: redirect the build (`> /tmp/build.log 2>&1`) and grep
  `grep -E "Tests run:|BUILD|ERROR" /tmp/build.log | grep -v '^{'`.
* The compiler runs with `-Xlint:all,-classfile -Werror`: any new warning fails the build. The `WARNING:` lines from
  the Maven JVM (`jansi`, `Unsafe`) are not from the project.
* Toolchain seen: Java 25.0.5, Maven 3.9.11 (through the wrapper), Podman 5.8.9, git 2.56.1.
* Tests that read the docs (`EventCatalogueTest`) use the relative path `../docs/architecture/data-formats.md`, so they
  need the working directory `jchaos/daemon/` (Maven does that).
* Dependency vulnerability scan (D6, 2026-12-02): after `verify`, run `jchaos/scripts/scan-deps.sh` (Trivy over
  `target/quarkus-app`, exit 1 on HIGH or CRITICAL). First run downloads about 3 GB of databases to `~/.cache/trivy`;
  `TRIVY_OFFLINE=1` reuses them. Result and record: section 5.9.

## 3. Pinned versions and why

Quarkus is pinned to the latest **stable** platform release, as the security rules require.

| Item | Version | Note |
|------|---------|------|
| Quarkus platform | 4.0.1 | Latest stable (Maven Central, 2026-12-02). **Migrated from 3.40.2 on 2026-12-03 (owner decision, 5.9)**; was 3.40.1.2 at the first pin. Test artifact is `quarkus-junit` (not `quarkus-junit5`) |
| Maven (wrapper) | 3.9.11 | Wrapper type `script`, `distributionSha256Sum` set (checked against Central) |
| sqlite-jdbc | 3.54.1.0 | |
| flyway-core | 13.13.0 | SQLite support is in core, `flyway-database-sqlite` is not needed |
| json-schema-validator | 3.0.9 | For WP1.5 |
| assertj | 3.27.7 | |
| wiremock | 3.13.2 | |
| awaitility | 4.4.0 | Was 4.3.0 |
| maven-compiler-plugin / surefire / resources / build-helper / enforcer | 3.16.0 / 3.6.1 / 3.5.0 / 3.9.0 / 3.7.0 | build-helper was 3.8.0. Newer compiler and resources plugins exist only as 4.0.0 betas |

The pom has an `e2e` profile that adds `src/e2e/java` as a test source. Re-check versions before each phase.

## 4. What exists (`jchaos/daemon/src/main/java/jchaos/`)

Package rules (13.1.1): GitHub only through `GitHubGateway`, SQLite only through `StateStore`, `git` and `podman` only
through `ProcessRunner`, every external call has an explicit timeout, inject `java.time.Clock` and never call
`Instant.now()`. Intent-first for every external side effect: look up the object, record `intent`, make the call,
record `intent_done`.

| Package | Contents | State |
|---------|----------|-------|
| `config` | `JchaosConfig` (`@ConfigMapping(prefix="jchaos")`), `JchaosConfigValidator`, `Mode`, `ReleaseScheduleEntry`, `ConfigBeans` (Clock producer, startup validation), `Secrets`, `EnvSecrets` (environment secrets, `requireValid()`), `PrivateFiles` (0700 directories and 0600 files, `isPrivate`) | Implemented |
| `model` | `JobKind`, `JobState`, `CandidateStatus`, `TriageVerdict`, `Ulid` | Implemented |
| `store` | Contracts: `StateStore`, `StateReader`, `StateWriter`, row records (`Candidate`, `Job`, `CiRun`, `Event`, `DailyStats`, `CandidatePrerequisite`), `New*` and `*Patch` records, `ColumnPatch`, `Durability`, `InsertJobResult`, constants `EventTypes` and `SyncKeys`; helper `Intent`. Implementation: `SqliteStateStore` (writer thread, read connections, WAL), `SqliteWriter`, `SqlReader`, `ReadOnlyState` (read-only opener for `jchaosctl`), `StoreBeans` (the CDI `StateStore`, `$JCHAOS_HOME/state.db`), `StoreException`. Schema: `src/main/resources/db/migration/V1__schema.sql` (Flyway) | Implemented (WP1.3) |
| `git` | Contracts: `ProcessRunner`, `ProcessSpec`, `ProcessResult`, `ProcessException`, `MirrorManager`, `Worktree`, `WorktreeBase`, `Mount`, `UpstreamCommit`, `RepairReport`. Implementation: `DefaultProcessRunner`, `GitCommand` (hardened git invocations), `GitReader`, `GitMirrorManager`, `IntakeRepository`, `CredentialScan`, `SafeDelete`, `GitVersion`, `MirrorLock`, `GitBeans` (CDI producers of the runner, the lock and the intake repository) | Implemented (WP1.4, 2.1, 2.7) |
| `podman` | `PodmanClient`, `ContainerSpec` (validating), `ContainerState`, `EgressCheck`, `CliPodmanClient` | Implemented (WP2.2) |
| `supervisor` | `ContainerSupervisor`, `LaunchRequest`, `LaunchResult`, `UntrustedFiles`, `classify/` (`BobOutcomeClassifier`, `Classification`, `Facts`, `ResultState`) | Implemented (WP2.4, 2.5); `tick()` is not scheduled |
| `github` | `Markers`, `Labels`, `DefaultGitHubGateway` (complete REST & code writes, ref allowlist, token redaction, stage refusal, branches, PRs, reviews, merges, empty commits, Actions runs/jobs/logs), `GatewayOperation`, `OpContext`, `Created`, `Conditional`, snapshots (`IssueSnapshot`, `PullSnapshot`, `ReviewSnapshot`, `WorkflowRun`, `WorkflowJob`, `RateLimit`), `IssueUpdate`, `MergeResult`, `PushResult`, `UpdateBranchResult` | Implemented (WP3.1, WP4.1) |
| `publish` | `PublicationLoop`, `Publisher`, `LabelMirror`, `Templates`, `TextSanitizer` | Implemented (WP3.5, WP3.7) |
| `watch` | `LedgerWatcher` (watch cycle, watermark, heartbeat, T1-T14 trigger evaluation, PR janitor, merge train orchestration), `StateMachine` (candidate state transition matrix), `triggers/` (T2, T4, T5, T7, T8, T11, T12, T14 pure functions), `prereq/` (`PrerequisiteGraph`, `PrerequisiteService`, `PrerequisiteResolution`) | Implemented (WP3.4, WP4.2, WP4.3) |
| `gate` | `CiTracker` (actions runs, start/run timeout timers, retrigger counting), `MergeGate` (G1-G5 gates, commit carry-over), `train/` (`MergeTrain`, queue ranking, update-branch, squash merge) | Implemented (WP4.4, WP4.6) |
| `pr` | `ResultProcessor` (author push, branch creation, PR open, review posting, fix handling, `CANNOT_BACKPORT` paths, ceilings), `Janitor` (stale PR closing, orphan branch deletion) | Implemented (WP4.5) |
| `release` | `ReleaseState`, `BumpState`, `ReleaseRecord`, `ReleaseBumpRecord`, `Schedule`, `ScheduledRelease`, `ReleaseOrchestrator` (T9, branch cut, CI wait, tag, release/failure issues, `release-verify`), `bump/` (`VersionBumpService`, `VersionNumbers`, `T13VersionBumpTrigger`) | Implemented (WP5.1, WP5.2, WP5.3) |
| `result` | `JobInput`, `JobResult`, `Outcome`, `JobContract` (schema validation), `ResultChecker` (the checks of 14.3 the schemas cannot express), `ResultContext`, `UpstreamCommits` | Implemented (WP1.5) |
| `ops` | `CommandConsumer` (operator command files, 14.4), `OperatorCommand`, `CommandFiles`, `DiskGuard`, `AlertEngine` (central alerting rules), `AlertTick`, `DailyReportGenerator`, `BackupService`, `DaemonLifecycle`, `LogRetention`, `InstanceLock`, `BootId`, `SecretRedactor`, `RedactingLogFilter`, `DoctorCheck` implementations | Implemented (WP1.6, WP3.3, WP3.5, WP3.7) |
| `cli` | `JchaosCommand` (`@TopCommand`), `StatusCommand`, `StatusReport`, `DoctorCommand`, `WriteCommand`, `PauseCommand`, `ResumeCommand`, `ScanNowCommand`, `CancelCommand`, `GcCommand` | Implemented |
| `dispatch` | `DispatchRules` (rules 1 to 6, pure), `Dispatcher` (the `@Scheduled` loop), `LaunchPlanner`, `DefaultLaunchPlanner` | Implemented (WP3.3) |
| `recovery` | `RecoveryPass` (steps of 3.4.3, one `recovery_pass` event), `RecoveryReport`, `DatabaseRecovery` (move-aside of an unusable `state.db`, rebuild of `candidates` from markers, `db_rebuilt`) | Implemented (WP6.1); `reconcile/` (`GitHubReconciler`, `ReconcileRow`, `ReconcileReport`) implemented and tested (WP6.2) |

Outside the Maven module: `jchaos/scripts/release.sh` (WP5.4, executable, `shellcheck` clean), and from phase 2
`jchaos/scripts/agent-entrypoint.sh`, `jchaos/docker/Dockerfile.stub`, `jchaos/docker/stub/bob` and
`jchaos/docker/prompts/*.md` (WP2.3). The real `Dockerfile.agent` is phase 7.

Tests (`src/test/java/jchaos/`), 791 in total after WP3.3 (the per-class counts below date from the end of phase 1; the WP3.3 classes are listed in 5.10; section 5.5 lists the additions, and `ops/LogRetentionTest` and `store/SchemaColumnsTest` (2) came after): `ApplicationBootTest` (4); `cli/JchaosctlTest` (2),
`cli/StatusReportTest` (7); `config/ConfigBootTest` (4), `config/EnvSecretsTest` (5), `config/JchaosConfigTest` (8),
`config/ReleaseScheduleEntryTest` (17); `git/DefaultProcessRunnerTest` (14), `git/ProcessSpecTest` (5);
`github/GatewayContractTest` (4), `github/MarkersTest` (20); `model/UlidTest` (5); `ops/DaemonLifecycleTest` (9),
`ops/DoctorChecksTest` (6), `ops/InstanceLockTest` (3), `ops/RedactingLogFilterTest` (3), `ops/SecretRedactorTest` (7);
`podman/ContainerSpecTest` (3); `release/ReleaseRecordsJsonTest` (4), `release/ReleaseScriptTest` (15),
`release/ScheduleTest` (14); `result/JobContractTest` (57), `result/ResultCheckerTest` (9); `store/EventCatalogueTest`
(4), `store/IntentTest` (2), `store/SchemaMigrationTest` (1), `store/SqliteStateStoreTest` (34). Test support in
`src/test/java/jchaos/fakes/`: `FakeExecutables` (fake `git`, `podman`, `make` ... on a `PATH` directory, with call
recording) and `TestConfig` (a `JchaosConfig` for unit tests).

`EventCatalogueTest` keeps the code and `data-formats.md` in step in both directions (event types of 14.5, sync keys of
14.2, `CHECK` lists of the DDL in 14.1, the `jobs_one_active` states). If you add an event type or key, **add it to the
document first** (with the owner's approval) and then to the code.

## 5. WP1.2 handoff note (13.5.7 format)

```
WP 1.2 handoff
Commit(s):         none (work is uncommitted; the owner did not ask for commits)
Files:             created: all of jchaos/daemon/** (see section 4); no file outside jchaos/daemon and this log
Provides:          the contracts of section 4. Key signatures:
                   StateStore.write(Durability, Function<StateWriter,T>), run(...), appendEvent(NewEvent), backupTo(Path)
                   Intent.begin(StateStore, action, target, Optional<bugId>, Optional<jobId>) -> Intent; Intent.done(result)
                   ProcessRunner.run(ProcessSpec) -> ProcessResult; runChecked(...)
                   MirrorManager: ensureMirror, fetchOrigin, fetchUpstream, repair, freeBytes, originBase, resolve,
                      exists, isAncestor, commitsBetween, commitsSince, findUpstreamCommitByBug, bugOnBase, showFile,
                      changedPaths (commit, and base..head), addedLines, parents, isEmptyCommit, subject,
                      checkCleanMerge, createEmptyCommit, createFileEditCommit, createAnnotatedTag, deleteLocalBranch,
                      createWorktree, removeWorktree, listWorktrees
                   PodmanClient: run, inspect, inspectJson, kill, remove, saveLogs, listJobContainers, imageExists,
                     imageLabel, podmanWorks, checkEgress
                   GitHubGateway: reads (backportIssues, issue, findIssueByMarker, findIssueByTitle, openBackportPulls,
                     pull, findPullByHead, reviews, workflowRuns, workflowJobs, jobLog, remoteBranch, remoteBranches,
                     remoteTag, authenticatedLogin, rateLimit, labels); ledger writes (ensureIssue, ensureIssueByTitle,
                     updateIssue, ensureComment, setIssueLabels, ensureLabel); code writes (pushBranch, pushTag,
                     deleteBranch, ensurePull, updatePull, closePull, setPullLabels, postReview, mergePull, updateBranch)
Tests:             cd jchaos/daemon && ./mvnw -B -ntp verify : 72 run, 0 failed, BUILD SUCCESS
Deviations:        see "Deviations" below
Change requests:   see section 5.2
Open questions:    see section 7
Follow-ups:        WP1.3 to WP1.6 and the early-start items (section 8)
```

### 5.1 Design gate review status

| # | Item | Status |
|---|------|--------|
| 1 | Gateway records `intent` and `intent_done` itself | Accepted |
| 2 | Pairing by intent event id, both intent events `Durability.FULL` | Accepted. Doc change request DCR-1 |
| 3 | READ / LEDGER / CODE classification (PR close, PR labels, branch delete are CODE) | Accepted |
| 4 | Review events | **Changed:** `postReview(ctx, pr, headSha, ReviewEvent event, body)` with `ReviewEvent {COMMENT, APPROVE, REQUEST_CHANGES}`. The daemon always passes `COMMENT` (single identity, security-model 11). The other values are for a possible second reviewer identity; adding one would need a doc change to security-model 11 plus a second credential |
| 5 | `ensureComment` dedupe line | Accepted: hidden line `<!-- jchaos:comment <key> -->`, robust when the text changes between attempts. Doc change request DCR-2 |
| 6 | Marker roles | Accepted. Doc change request DCR-3 |
| 7 | `jchaos.model` package | Accepted. Doc change request DCR-4 |
| 8 | `Worktree` carries mounts | Accepted (`Mount` stays in `jchaos.git`) |
| 9 | Image label for the Bob version | **Changed** to `jchaos.bob-version` (hyphen, config-key style; the container labels `jchaos.job_id`, `jchaos.bug_id`, `jchaos.kind` keep their underscores as the docs write them). Doc change request DCR-5. The Dockerfile (phase 7) must set it |
| 10 | `ContainerSpec` release rule, `MERGING` label, `repo.tag-prefix` optional, `image.tag` required, `jchaos.home` | Accepted |
| 11 | Deviations: wrapper location, `host-enabled` omitted, default `proxy.allowed-hosts` | Accepted. Doc change request DCR-6. `ApplicationBootTest` guards the no-listener rule. The proxy default is a best guess until `plan.md` resolves the Bob hostnames |
| 12 | Open questions of section 7 (how far to go after the gate, and whether to commit) | **Answered 2026-11-23: do not commit. The owner then closed the gate and asked for all remaining phase 1 steps**, which are done (section 5.4). DCR-1 to DCR-12 are applied to the docs (section 5.2) |

### 5.2 Doc change requests

**All twelve requests were applied to `jchaos/docs/` on 2026-11-23, with the owner's permission** ("you can update the
architecture docs as needed"). The table is kept as a record of what changed and why. DCR-12 was applied only to
`workspaces-and-git.md` 9 (the intro); the other `master` mentions in `configuration-and-operations.md` are about the
seed check and branch protection and stay as they are. `EventCatalogueTest` no longer filters `skipped`. DCR-1 to DCR-6
come from the design gate (section 5.1). DCR-7 to DCR-12 come from the review of 2026-11-23 (section 5.3).

| # | File and section | Proposed change |
|---|------------------|-----------------|
| DCR-1 | `daemon-design.md` 3.4.5, `state-model.md` 4.5 | List `intent` and `intent_done` among the transactions written with `Durability.FULL` (the code is ahead of the doc). They are paired by the id of the `intent` event, carried in `intent_done` as detail field `intent` |
| DCR-2 | `state-model.md` 4.2 or `data-formats.md` 14 | Document the hidden dedupe line `<!-- jchaos:comment <key> -->` that `ensureComment` appends, next to the `jchaos:v1` markers |
| DCR-3 | `data-formats.md` 14 or `state-model.md` 4.2 | Add the release marker shapes: bump PR `{"release":"<tag>"}`, report issue `{"release":"<tag>","issue":"report"}`, failure issue `{"release":"<tag>","issue":"failure"}` |
| DCR-4 | `implementation.md` 13.1.1 | Add the package `jchaos.model` (shared enums, `Ulid`) to the package table |
| DCR-5 | `agent-containers.md` 7.1, `configuration-and-operations.md` 10.2 (doctor check) | Name the image label that holds the Bob version: `jchaos.bob-version` |
| DCR-6 | `implementation.md` 13.10 and every `./mvnw -f jchaos/daemon/pom.xml` | The build command is `cd jchaos/daemon && ./mvnw verify` (the wrapper lives in `jchaos/daemon/`) |
| DCR-7 | **Remove `backport-skip`, `backport-accept`, T10 and the `skipped` status.** Owner decision of 2026-11-23: in stage mode the human only reviews what happened and does not interact with jchaos. The code is ahead of the docs. Places: `architecture.md` line 30; `state-model.md` lines 8, 17, 38, 54 (`skipped` row), 61 (`status:skipped`), 64 and 65 (both labels), 80 (the watcher looks for them); `pull-request-lifecycle.md` diagram lines 21 and 22 (`STAGED --> SKIPPED`, `EXCLUDED --> STAGED`), 38, 41, 159, 161; `jobs-and-scheduling.md` line 31 (only T1 applies in stage mode), line 47 (delete T10), line 91 (drop `skipped` from the cascading-failure list); `daemon-design.md` lines 178 (the watcher applies only T1), 193 to 194, 206, 207, 214; `data-formats.md` 14.1 line 28 (remove `'skipped'` from the `status` CHECK); `implementation.md` line 359 (phase 3 acceptance), line 366 (WP3.4: T1 only), lines 478 to 479 (stage-mode manual test, step 5) | Proposed wording for the stage-mode paragraph of `daemon-design.md` 3.5.3: "In stage mode a human reviews the issues, comments and daily summaries that the system wrote. There is no human input: the system has no stage-mode labels, and `jchaos-paused` on the control issue is the only human label." The ledger watcher still reverts edits of system-owned labels in both modes. Once applied, `EventCatalogueTest.enumsMatchTheCheckConstraints` can drop its `skipped` filter |
| DCR-8 | **Time zone: all "local" times become UTC** (owner decision). `configuration-and-operations.md` 10.1: `scan.cron` ("host local time (02:00)" becomes "UTC (02:00)") and `release.schedule` ("in host local time" becomes "in UTC"); `jobs-and-scheduling.md` 5.4.1 lines 134 ("00:00 host local time" becomes "00:00 UTC") and 184 ("local time" becomes "UTC"); `data-formats.md` 14.1 line 98 (`daily_stats.day`: "local date" becomes "UTC date") | The injected `Clock` is `Clock.systemUTC()` (`ConfigBeans`). WP3.2 must set the time zone of the cron trigger to UTC, and `scan.since` dates are UTC |
| DCR-9 | `configuration-and-operations.md` 10.1, the validation sentence | Add the rules the validator enforces: `limits.max-triage-containers` at most `limits.max-containers`; `limits.ccache-gb` and `limits.min-free-gb` at least 1; `ci.workflow` contains no `/`; `proxy.url` is an http(s) URL; every `proxy.allowed-hosts` entry is a host name |
| DCR-10 | `implementation.md` 13.2 and the 13.6 WP1.1 row | The test artifact is `quarkus-junit`, not `quarkus-junit5` |
| DCR-11 | `state-model.md` 4.5 | `daily_stats` has five columns (`day`, `jobs_started`, `tokens_used`, `cost_used`, `turns_used`) as in `data-formats.md` 14.1: list all of them or refer to 14.1 |
| DCR-12 | `workspaces-and-git.md` 9 and `configuration-and-operations.md` 10.1 (optional) | Where the text says `master` for the fork's base branch, say "the base branch (`repo.base-branch`, default `master`)". The code uses `MirrorManager.originBase()` and `WorktreeBase.BaseTip` |

### 5.3 Review of 2026-11-23 (implementation against the architecture)

Scope: config, data formats, contracts, cross-cutting rules, build and tests, against all of `jchaos/docs/`. The six
files that were modified outside the earlier session were read: they match this log and changed no contract. They add
validator rules (DCR-9) and `ColumnPatch.NULL`, a sentinel that means "set the column to NULL". `JobPatch` cannot clear
`started_at`, `finished_at`, `exit_code` or `result_json`, and `CandidatePatch` cannot clear `triage_verdict`,
`issue_number`, `failure_reason` or `merge_commit`.

No violation of the 13.1.1 rules was found (no `Instant.now()`, `ProcessBuilder`, `java.sql`, HTTP client, listener or
secret in `main`). Row records, enums, `EventTypes`, `SyncKeys`, the release JSON shapes, the default schedule and the
config defaults match the docs. Dependency pins are the latest stable versions.

Result: 16 findings (F1 to F16).

| Outcome | Findings |
|---------|----------|
| Fixed in code | F1 `MirrorManager` operations, F2 `repo.base-branch`, F4 label semantics, F5 `.gitignore` and `wrapperSha256Sum`, F14 `ContainerSpec` javadoc; F9 was settled by the owner's decision to remove `backport-skip`, `backport-accept` and `skipped` (also fixed in code) |
| Doc change requested | F3 (DCR-8, the owner chose UTC), F9 (DCR-7), F11 (DCR-9), F12 (DCR-10), F13 (DCR-11), F2 (DCR-12, optional) |
| Open question | F6 and F7 (section 7, items 4 and 5) |
| Test note | F8, six tests for WP1.4 (section 8) |
| No action | F10 (`ReleaseScheduleEntry` stays in `jchaos.config`), F15 and F16 (notes in section 8) |

Contracts that changed in this review:

* `MirrorManager`: new `changedPaths(base, head)`, `addedLines(base, head)`, `parents(sha)`, `isEmptyCommit(sha)`,
  `subject(sha)` and `deleteLocalBranch(name)` (needed by the 8.2 pre-push checks, the 8.3 G1 carry-over, the 5.3.1
  prerequisite check and recovery step 5). The constant `ORIGIN_MASTER` became the method `originBase()` (from
  `repo.base-branch`). `WorktreeBase.MasterTip` was renamed `BaseTip`. `UPSTREAM_MASTER` stays.
* `GitHubGateway.setIssueLabels` and `setPullLabels` make only the system-owned labels equal to the given set and
  never touch other labels. A non-system label throws `IllegalArgumentException` (`Labels.requireSystemOwned`, covered
  by `GatewayContractTest.settingLabelsRejectsHumanLabels`).
* `Labels.BACKPORT_SKIP`, `Labels.BACKPORT_ACCEPT`, `CandidateStatus.SKIPPED` and the label `status:skipped` were
  removed (DCR-7). `jchaos-paused` stays.
* Javadocs say "base branch" where they said `master` for the fork. The `ContainerSpec` javadoc names `JOB_KIND`.
* Build: `jchaos/daemon/.gitignore` (`target/`) and `wrapperSha256Sum` in `maven-wrapper.properties` (the jar was
  checked against Maven Central).
* Unchanged on purpose: the clock stays `Clock.systemUTC()` (DCR-8).

The numbered list below is the original list of decisions. Item numbers in the table above are the review order, not
the list numbers below.

### Decisions the owner should review

1. New package `jchaos.model` (shared enums, `Ulid`). It is not in the 13.1.1 table.
2. `GitHubGateway` records `intent` / `intent_done` itself for every write. Callers do not. Idempotent creates return
   `Created<T>(value, created)`.
3. Intent pairing uses the id of the `intent` event: `intent_done` carries it as detail field `intent`.
   `StateReader.openIntents()` returns the unpaired ones.
4. Both intent events are written with `Durability.FULL`. The docs only list job transitions and `READY` results as FULL.
5. Stage mode: READ and LEDGER operations are allowed, CODE operations (pushes, PRs, PR labels, reviews, merges,
   branch deletion, `update-branch`) throw `StageModeException` and record `stage_blocked`. Issue labels are LEDGER.
6. Reviews: the daemon always passes `ReviewEvent.COMMENT` (GitHub does not let a PR author approve or request
   changes on their own PR, and the verdict lives in the daemon, G1). The event is a parameter so a second reviewer
   identity can be added later without changing callers (changed during the gate review).
7. `ensureComment(ctx, number, dedupeKey, body)` appends a hidden line `<!-- jchaos:comment <key> -->` to find its own
   comment again. This is separate from the `jchaos:v1` markers.
8. Marker roles in `Markers`: bump PR `{"release":"<tag>"}`, release issue `{"release":"<tag>","issue":"report"}`,
   failure issue `{"release":"<tag>","issue":"failure"}`.
9. `Worktree` carries its `mounts`, so reference clones can replace worktrees (risk in implementation.md) without
   changing callers.
10. The image label that holds the Bob version is named `jchaos.bob-version` (the docs say "a Bob version label" only;
    changed from `jchaos.bob_version` during the gate review).
11. `ContainerSpec` rejects a `release` container with a network or the Bob key.
12. `CandidateStatus.MERGING` maps to the label `status:reviewing` (4.3).
13. `repo.tag-prefix` is an `Optional<String>` (an empty-string default does not bind).
14. `jchaos.image.tag` is required and has no default. `jchaos.home` comes from `JCHAOS_HOME`.

### Deviations from the documents

* The Maven wrapper is in `jchaos/daemon/` (13.2 layout), so the build command differs from the one in the text.
* `quarkus.http.host-enabled` is omitted from `application.properties`: no HTTP extension is on the classpath, so the
  key only produces an "unrecognized key" warning. `ApplicationBootTest` asserts that
  `io.quarkus.vertx.http.runtime.HttpConfiguration` is absent, so a listener cannot appear unnoticed.
* Default `proxy.allowed-hosts` is `*.us-east.bob.ibm.com,api.us-east.bob.ibm.com,login.ibm.com,myibm.ibm.com,bugs.openjdk.org`
  (IBM's Bob firewall documentation, plus JBS; changed from the two-host guess by D9, 2026-12-02). `plan.md` still lists
  whether a real run needs more hosts as open (WP7.2, WP7.3).

### 5.4 Phase 1 handoff notes (WP1.3 to WP1.6, WP5.1, WP5.4)

All of these: **Commit(s):** none (the owner said not to commit). **Tests:** `cd jchaos/daemon && ./mvnw -B -ntp verify`,
266 run, 0 failed, BUILD SUCCESS. No contract signature changed in phase 1 (the one doc fix is the `ReleaseScheduleEntry`
javadoc, which said "host local time" where the docs say UTC).

```
WP 1.3 handoff (StateStore implementation, Flyway schema)
Files:             main: store/SqliteStateStore, SqliteWriter, SqlReader, ReadOnlyState, StoreBeans, StoreException,
                   SqlFunction; resources: db/migration/V1__schema.sql (copied exactly from data-formats.md 14.1)
                   test: store/SqliteStateStoreTest (34), store/SchemaMigrationTest (1)
Provides:          SqliteStateStore.open(Path, Clock) (runs Flyway, then opens the writer thread and read connections:
                   WAL, busy_timeout=5000, foreign_keys=ON, synchronous per Durability); ReadOnlyState.open(Path)
                   (read-only, never migrates, used by jchaosctl); the CDI StateStore at $JCHAOS_HOME/state.db
                   (created on first injection, so jchaosctl commands that do not inject it never create the file)
Deviations:        none
Open questions:   section 7 item 4 (resolved 2026-12-02, D5: `commandApplied(String)` was added later, see there)
Follow-ups:       db_rebuilt recovery (3.4.3) is phase 6. backupTo and integrityProblems exist and are tested
```

```
WP 1.4 handoff (ProcessRunner implementation, fake-executable harness)
Files:             main: git/DefaultProcessRunner; test: git/DefaultProcessRunnerTest (14), fakes/FakeExecutables
Provides:          DefaultProcessRunner(Clock): no shell, explicit timeout that kills the whole process tree, minimal
                   environment (only what the ProcessSpec adds), bounded stdout and stderr capture, secret env values
                   masked in everything it returns or throws. FakeExecutables.in(dir).script/respond(name, ...) installs
                   bash fakes that record their calls (calls(name) gives working dir and args); pin(spec) sets PATH
Deviations:        DefaultProcessRunner resolves a bare command name in the CHILD's PATH itself, because
                   java.lang.ProcessBuilder resolves it with the parent's PATH, which would defeat the fakes and the
                   minimal environment
Follow-ups:       DefaultProcessRunner is NOT a CDI bean yet: phase 2 adds a producer next to MirrorManager and
                   PodmanClient. Fake scripts append /usr/bin:/bin to their own PATH after recording the call
```

```
WP 1.5 handoff (result.json and job.json validators)
Files:             main: result/{Outcome, JobInput, JobResult, JobContract, UpstreamCommits, ResultContext, ResultChecker};
                   pom.xml (maven-resources-plugin copies ../skills/jchaos-job-contract/*.schema.json to
                   target/classes/schemas in process-resources); test: result/JobContractTest (57), ResultCheckerTest (9)
Provides:          JobContract.validateJob(json) / validateResult(json) -> List<String> problems; parseResult(json);
                   ResultChecker.check(json, ResultContext) -> Checked(Optional<JobResult>, problems) with the checks
                   of 14.3 the schemas cannot express; JobInput.of(...).with*(...).toJson() for the supervisor
Deviations:        the schemas' $id values ("jchaos.job.v1") are not absolute IRIs, which json-schema-validator 3.0.9
                   rejects. JobContract rewrites the id to "urn:jchaos:<id>" in memory; the schema files are unchanged.
                   The validator uses Jackson 3 types internally (API: SchemaRegistry.withDefaultDialect(DRAFT_2020_12),
                   schema.validate(String, InputFormat.JSON)); the daemon's own JSON stays on Jackson 2
Follow-ups:       the supervisor (phase 4) builds ResultContext from the candidate row and the mirror
```

```
WP 1.6 handoff (lifecycle, lock, jchaosctl skeleton, Secrets, log redaction)
Files:             main: config/EnvSecrets; ops/{DaemonLifecycle, InstanceLock, BootId, SecretRedactor,
                   RedactingLogFilter, DoctorCheck, DatabaseIntegrityCheck, DiskSpaceCheck, CredentialsCheck,
                   MasterSeedCheck}; cli/{JchaosCommand, StatusCommand, StatusReport, DoctorCommand};
                   application.properties (logging). test: config/EnvSecretsTest, cli/{StatusReportTest, JchaosctlTest},
                   ops/{DaemonLifecycleTest, DoctorChecksTest, InstanceLockTest, SecretRedactorTest,
                   RedactingLogFilterTest}, config/ConfigBootTest, release/ReleaseRecordsJsonTest
Provides:          java -jar target/quarkus-app/quarkus-run.jar          = the daemon (jchaosd)
                   java -jar target/quarkus-app/quarkus-run.jar status   = jchaosctl status (mode, daemon running or
                                                                           stopped, PAUSE, last heartbeat)
                   java -jar target/quarkus-app/quarkus-run.jar doctor   = jchaosctl doctor (exit 1 on any FAIL)
                   New DoctorCheck beans are picked up by DoctorCommand automatically (one class per check)
Startup order:     credentials -> instance lock -> open and migrate the database -> boot_id compare (reboot_detected)
                   -> daemon_started event. Shutdown: daemon_stopped event, lock released. The scheduler stays halted
                   until the phase 6 recovery pass exists, so the running daemon dispatches nothing
Verified on the packaged jar (not only in unit tests), 2026-11-23: the daemon starts; a second instance exits 1 with
                   "another jchaosd instance holds ...jchaosd.lock"; a missing or malformed key exits 1 naming the
                   variable and no value; the schema is created (flyway) and `status` shows the mode and the heartbeat
                   (`never` until the watcher exists); SIGTERM records daemon_stopped; neither the console log, the
                   file log ($JCHAOS_HOME/logs/jchaosd.log) nor state.db contains the key values
Deviations:        (1) The daemon and jchaosctl are one application: no subcommand = daemon, a subcommand = jchaosctl.
                   The lifecycle starts from JchaosCommand, not from a StartupEvent, so jchaosctl never takes the lock
                   or opens the database for writing. (2) The %prod log file path has a default,
                   ${JCHAOS_HOME:/var/jchaos}, because Quarkus expands it while packaging, when JCHAOS_HOME is unset;
                   at run time an unset JCHAOS_HOME still fails the boot through jchaos.home. (3) RedactingLogFilter
                   formats the record first (ExtFormatter.formatMessage) and stores the redacted text with NO_FORMAT;
                   replacing only the message resets the printf style and left "%s" in the log (found on the jar, covered
                   by RedactingLogFilterTest). Exceptions attached to a record are not redacted (no code puts a secret in
                   one: messages name variables only)
Open questions:   (a) SIGTERM ends the JVM with exit status 143, so the systemd unit (phase 7 / 13.8) needs
                   SuccessExitStatus=143 or the stop looks like a failure. (b) The master seed check, token scopes and
                   clock skew checks of doctor are not implemented (items 4 and 5 of section 7): MasterSeedCheck is a
                   placeholder that reports SKIPPED. (c) The disk check uses limits.min-free-gb (40 GiB by default), so
                   `doctor` fails on a small dev machine; that is the intended behaviour
Follow-ups:       jchaosctl jobs, pause, resume, release-verify and the command-file mechanism (14.4) are not
                   implemented; the PAUSE file is only reported by status. The daemon runs the same doctor checks at
                   startup in the docs (10.2); DaemonLifecycle does not run them yet (nothing to check before phase 2)
```

```
WP 5.1 handoff (schedule due rule)
Files:             main: release/Schedule, release/ScheduledRelease; test: release/ScheduleTest (14)
Provides:          Schedule.of(scheduleString, tagPrefix, Optional<LocalDate> scanSince) (validates through
                   ReleaseScheduleEntry.parse); schedule.evaluate(Instant now, Predicate<String> recorded) ->
                   Decision(Optional<ScheduledRelease> release, List<ScheduledRelease> missed). `recorded` answers
                   "does sync_state hold release:<tag>?". Pure and clock driven; times are UTC (due from 00:00 UTC)
Rules implemented: due = date <= today (UTC) and date >= scan.since; the LATEST due entry is released unless it has a
                   record; every EARLIER due entry without a record is missed (also when the latest one already has a
                   record, because it is superseded); entries before scan.since are ignored, never missed; nothing is
                   released after the last entry
Deviations:        none. The tag name is <repo.tag-prefix>jdk-<version>-ga (plain concatenation: the docs do not say
                   where the prefix goes)
Follow-ups:       the T9 caller (phase 5) checks production mode, writes the release_missed events and the `missed`
                   release:<tag> records for Decision.missed, and cuts the branch for Decision.release. "The next
                   unreleased entry" for the version bump (T13) is not in Schedule yet (WP5.2)
```

```
WP 5.4 handoff (release.sh)
Files:             jchaos/scripts/release.sh (mode 755, shellcheck clean); test: release/ReleaseScriptTest (15)
Provides:          input env RELEASE_VERSION (11.0.<update>), RELEASE_DATE (YYYY-MM-DD), optional JOBS; runs in
                   /workspace, writes /job/release.log whose FIRST line is `RESULT: PASS` or `RESULT: FAIL <code>`
                   (written last through an EXIT trap, so an unexpected error still gives SCRIPT_ERROR); exit 0 or 1.
                   Steps: version-numbers check (DEFAULT_VERSION_UPDATE and DEFAULT_VERSION_DATE) -> bash ./configure
                   -> make [JOBS=n] images -> the one build/*/images/jdk/bin/java must report the scheduled version
                   (a suffix after it, -internal or +<build>, is accepted; 11.0.3 or 11.0.34.1 are not)
Reason codes:      VERSION_MISMATCH (also a missing version-numbers file), BAD_INPUT, CONFIGURE_FAILED, BUILD_FAILED,
                   JAVA_MISSING, JAVA_VERSION_MISMATCH, SCRIPT_ERROR. The docs fix only VERSION_MISMATCH; the others
                   are mine and appear in the failure issue text. The daemon's own event reason is RELEASE_JOB_FAILED
Deviations:        WORKSPACE_DIR and JOB_DIR override /workspace and /job (for tests only; the daemon never sets them).
                   The script needs no network and no secret and prints neither
Open questions:   ~~the exact java -version comparison~~ **Resolved 2026-12-03 (owner decision): the rule above is
                   final (first line, quoted version, suffix from the first - or + dropped, exact match; date and vendor
                   ignored) and is now written into implementation.md 13.3.3, jobs-and-scheduling.md 5.4.1 and plan.md.**
                   Still open for phase 7/8: what the real seeded tree prints (plan.md "Version Check Format").
                   configure gets no flags (no ccache option): add them with the phase 7 image if the build needs them
Tests:             the harness uses fake configure, make and java; nothing is built
```

### 5.5 Security review (2026-11-26): fixes and doc changes

A security review of the phase 1 code and the design gave ten findings (S1 to S10). The owner asked for S2, S4, S6 and S9
in code, the rest folded into the work packages, and the architecture updated for S1. Committed in `07a8818dae`.

```
Code done (280 tests, BUILD SUCCESS):
S2  JchaosConfigValidator: proxy.allowed-hosts accepts an exact host or "*." plus at least two labels (no "*", no "*.com");
    proxy.url with userinfo is rejected. +3 tests (JchaosConfigTest)
S4  ProcessSpec.toString shows names only (no env values, no stdin). DefaultProcessRunner masks secrets BEFORE truncating
    output (capture limit = maxOutputBytes + longest secret; a trailing partial secret is dropped when the capture was cut).
    +3 tests (ProcessSpecTest, DefaultProcessRunnerTest)
S6  config/PrivateFiles (0700/0600). SqliteStateStore.open and InstanceLock.acquire create files owner-only. New doctor check
    ops/PermissionsCheck ("file permissions": home, state.db and -wal/-shm, lock, jchaos.properties, logs).
    +tests: DoctorChecksTest (3), InstanceLockTest, store/StatePermissionsTest (new), JchaosctlTest expects the new line
S9  InstanceLock.acquire(Path, Duration) retries; DaemonLifecycle waits STARTUP_WAIT = 2 s for the lock, so a concurrent
    `jchaosctl status` probe (which takes the lock to test it) cannot make the daemon refuse to start.
    DaemonLifecycle gained a package-private 5-argument constructor (lockWait); the public ones are unchanged.
    +tests: DaemonLifecycleTest, InstanceLockTest

Docs changed (architecture, S1 and the folded items):
S1  workspaces-and-git.md new section 9.1 "Trust boundary: the job repository belongs to the agent" (bundle delivery,
    intake repository, hardened GitCommand, git >= 2.45.1, safe delete, reference clones as fallback); layout tree.
    Edited to match: pull-request-lifecycle 8.2 steps 1-2, agent-containers 7.2 (Command, Mounts) and 7.5.3,
    security-model (new bullet, path checks now on the intake repository), daemon-design 3.4.3 steps 1 and 5,
    data-formats 14.3 (head_sha = tip of the bundle; text only), configuration-and-operations 10.1 (host and proxy.url
    rules) and 10.2 (UMask=0077, doctor: file permissions and git version).
    implementation.md: 13.1.1 rows, WP2.7 (new), WP2.1/2.2/2.3/2.5/2.6, 3.1, 3.5, 4.5, gate row "Security review", 13.9.
Folded into work packages (not implemented):
S3  redact exception messages and MDC; add base64 and URL-encoded token forms to the masked values -> WP3.1
S5  dependency vulnerability scan, lock or enforcer check, drop the unused REST client until used -> 13.7 gate, pom
S7  strict repo.slug, base-branch and prefix validation plus git check-ref-format -> WP3.1; release.sh JOBS ^[0-9]+$ -> WP2.2
S8  result schema bounds, log file-name pattern, NOFOLLOW reads, byte-size check before reading -> WP2.5;
    escape @mentions and markers in published text -> WP3.5
S10 kill the parent first or the process group, ignore relative PATH entries -> WP2.2; backupTo path validation -> WP3.5
Open points:
 * The systemd unit needs UMask=0077 (doc says so; no unit file exists yet). Together with SuccessExitStatus=143 (section 7.7).
 * WP2.7 must confirm that git worktrees can be made safe; otherwise use the reference-clone layout (9.1).
 * ~~No dependency scan has been run.~~ Run on 2026-12-02 (D6, section 5.9).
 * PermissionsCheck is a DoctorCheck bean; it is listed by `jchaosctl doctor` but the daemon does not yet run doctor at startup.
```

### 5.6 Phase 1 gate record (13.7), 2026-11-27

The phase 1 gate of `implementation.md` 13.7, row by row. The owner decided to move to phase 2 with the deferrals below.

| Gate row | Result |
|----------|--------|
| Build | `cd jchaos/daemon && ./mvnw -B -ntp verify`: BUILD SUCCESS, 288 tests, 0 failures, no new warning (`-Xlint:all -Werror`). `-Pe2e` is required from phase 2 on, not for phase 1 |
| Acceptance | Phase 1 has no separate acceptance list beyond the WP deliverables; each WP's tests are named in its handoff note (5.4) |
| Tables | Event types, sync keys, `CHECK` lists and row records are tied to `data-formats.md` by `EventCatalogueTest`, `SchemaMigrationTest` and `SchemaColumnsTest` |
| Conformance review | Done on 2026-11-23 (5.3, F1 to F16): findings fixed, documented or listed as open (section 7) |
| Security review | Done on 2026-11-26 (5.5, S1 to S10): S1, S2, S4, S6, S9 done, the rest folded into WP2.2, 2.5, 3.1, 3.5. **Dependency vulnerability scan: was DEFERRED by the owner (2026-11-27); run on 2026-12-02 (D6, section 5.9): 0 CRITICAL, 0 HIGH, 1 MEDIUM, cleared on 2026-12-03 by the Quarkus 4.0.1 migration (owner decision): 0 findings at every severity**. The REST client is not a dependency, the enforcer plugin is configured |
| Docs | Deviations were folded into the docs with the owner's approval (DCR-1 to DCR-12, S1 changes, log retention and UTC notes). `plan.md` keeps the open items |
| Earlier phases | Not applicable (phase 1 is the first) |

### 5.7 WP2.1 (GitMirrorManager) and WP2.2 (PodmanClient): deviations and decisions

Full text of the deviations: [`workspaces-and-git.md` 9.2](docs/architecture/workspaces-and-git.md#92-implementation-decisions-and-deviations-wp21) (WP2.1) and [`agent-containers.md` 7.2.1](docs/architecture/agent-containers.md#721-implementation-notes-and-deviations-wp22-jchaospodmanclipodmanclient) (WP2.2). In short (all **confirmed by the owner 2026-12-02** as final architecture):

* Workspaces are **reference clones**, not worktrees (owner-confirmed): `worktrees/<id>` has `objects/info/alternates` to `mirror.git/objects`; the container gets the workspace read-write and `mirror.git/objects` read-only at the same absolute path.
* `GitCommand.forFreshWorkspace` is a narrow exception to rule 1 of 9.1 (provisioning only). Upstream fetch is `master` only. `checkCleanMerge` uses `git merge-tree --write-tree`. Tags are fetched without `+` and without prune (a moved tag fails loudly). `refs/jchaos/intake/<job_id>` is deleted with the job directory (**D8, resolved 2026-12-02**, 5.8 item 15). Intake rejects symlinks, submodules, `.git` and `.github` components. Bundle limit 64 MiB. `DefaultProcessRunner` ignores relative `PATH` entries and kills the parent before its listed descendants.
* Podman (owner-confirmed): `:z` on every bind mount; `--userns=keep-id:uid=1001,gid=1001`; tmpfs `mode=1777` for `/tmp` and `/home/agent`; the Bob key **is visible in `podman inspect`**, so `inspectJson` and `saveLogs` redact; the egress check needs `curl` in the agent image.


### 5.8 Phase 2 handoff (WP2.3 to WP2.6) and decisions to review

Format of 13.5.7. WP2.1, WP2.2 and WP2.7 are in 5.5 and 5.7. Everything of phase 2 is **uncommitted**.

**Built.**

| WP | Files (all under `jchaos/` unless a full path) | Tests |
|----|-----------------------------------------------|-------|
| 2.3 | `scripts/agent-entrypoint.sh`, `docker/Dockerfile.stub`, `docker/stub/bob`, `docker/prompts/{triage,author,fix,review}.md`; `skills/jchaos-job-contract/SKILL.md` (stale "git worktree" sentence) | `agent/AgentEntrypointTest` (11), `agent/StubBobTest` (9); image built and every scenario run by hand with real Podman, OOM included |
| 2.4 | `supervisor/classify/{BobOutcomeClassifier,Classification,Facts,ResultState}` | `BobOutcomeClassifierTest` (21) on `src/test/resources/bob-fixtures/*.jsonl` |
| 2.5 | `supervisor/{ContainerSupervisor,LaunchRequest,LaunchResult,UntrustedFiles}`; `git/GitBeans` gained the `IntakeRepository` producer; `GitMirrorManager`'s test constructor is now `public` | `ContainerSupervisorTest` (41, with `FakePodman` and `MutableClock`), `ApplicationBootTest` (+1: the supervisor is wired) |
| 2.5 prep | `result.schema.json` bounds: `adaptations` at most 50 items of 2000 characters, `tests.targets` at most 200 of 300, `findings` at most 100 (`file` 500, `note` 4000), `build.log` and `tests.log` match `^[A-Za-z0-9._-]{1,64}$` | `JobContractTest` (+11) |
| 2.6 | `daemon/src/e2e/java/jchaos/e2e/PhaseTwoScenariosTest.java` (profile `e2e`; the pom hook already existed) | 11 scenarios, real rootless Podman |

**Verification (2026-11-30).** `cd jchaos/daemon && ./mvnw -B -ntp -o verify`: BUILD SUCCESS, 581 tests, 0 failures, 0
errors, **0 skipped** (git, python3 and the fake executables all ran). `./mvnw -B -ntp verify -Pe2e` (needs network once
to fetch the `build-helper` plugin): BUILD SUCCESS, 592 tests, 0 skipped, so Podman really ran the 11 e2e scenarios
(success, triage, key not leaked, both limits, both outages, OOM, timeout, invalid/missing/crashing result, retention and
sweep, both hostile worktrees). No container, network or marker file is left behind. The JVM and Maven start-up warnings
of the log (Jansi, Guice `Unsafe`, ByteBuddy agent, sqlite-jdbc native access, the Quarkus `argLine` note) are not new.

**Decisions to review** (all in the docs; the section is named in brackets):

1. **Workspaces are reference clones** (**CONFIRMED 2026-12-02, owner decision**; `workspaces-and-git.md` 9.2). Every bind mount gets `:z` (owner's
   choice, because SELinux is enforcing here). `--userns=keep-id:uid=1001,gid=1001`; tmpfs `/tmp` and `/home/agent` use
   `mode=1777` (podman rejects `uid=` on `--tmpfs`, and `0700` leaves the tmpfs unusable) (`agent-containers.md` 7.2.1).
2. **The Bob key is visible in `podman inspect`** (**CONFIRMED 2026-12-02, owner decision**), so `inspect.json` and saved logs are redacted by `CliPodmanClient`
   (7.2.1, 13.3.4). The e2e test checks that neither key is in any file of the job directory or any event.
3. **Stub image base `ubi10/ubi-minimal:latest`** from `registry.access.redhat.com` (**CONFIRMED 2026-12-02, owner decision**, test only; the real image pins a
   digest and uses `registry.access.redhat.com`) (7.2.2).
4. **No skills mount.** Skills are baked into the image at `/opt/jchaos/skills`; the doc table of 7.2 said "mount, read-only".
   Consequence: a skills change needs a new image tag (7.5.4). **RESOLVED 2026-12-02, owner chose A (keep baked in):**
   skills are versioned with the image tag, and a skills, prompt or script change means an image rebuild and a new
   `image.tag`. Docs aligned: `agent-containers.md` 7.1, `configuration-and-operations.md` 10.2, `security-model.md`
   (new bullet), `implementation.md` WP7.4. Code: the `ContainerSpec` javadoc and the unused skills mount in the
   `CliPodmanClientTest` fixture.
5. **`/ccache` is mounted for `author`, `review` and `fix` only**, not `triage` or `release` (7.5.4).
6. **Bundle rules**: no commits means no bundle (git refuses an empty one); `READY` without a bundle is `INVALID_RESULT`;
   `base_sha` in `job.json` is **overwritten by the daemon** with the commit the workspace was created at (the tip may have
   moved since the dispatcher decided), and the daemon checks the bundle against its own `job_started` event, never against
   a file in `/job` (7.2.2, 7.5.4). The same event carries `ci_retriggers_left`.
7. **`bob.jsonl` shape.** ~~Assumed Gemini-CLI-like shape (`init`, `error{code,message}`, codes `MAX_TURNS_REACHED`,
   `AUTH_ERROR`, ...).~~ **PARTLY RESOLVED 2026-12-02 (D9, owner decisions):** the shape was **read from the source of
   Bob Shell 2.1.0** (`bob-2.1.0/`, minified `dist/bob.js`; `bob --version` and `bob run --help` were run, nothing else, no
   key). It is **not** verified by a run. Facts: `stream-json` has `message`, `tool_use`, `tool_result`,
   `error{timestamp,severity,message}` and `result{timestamp,status:"success",stats{task_id,duration_ms,session_costs,
   max_cost,tool_calls,tokens}}`; **no `init` event and no error `code`**. A limit is an `error` event ("The task reached
   the maximum of N turns." / "The task reached the cost limit of X (spent: Y).") followed by the normal `result`, and the
   exit is most likely 0. An expired key or an outage is **not an event**: Bob prints `Error: <title>. <description>` on
   stderr, exits 1, writes no `result`. Changes: `BobOutcomeClassifier` (limit wording `maximum of N turns`; `Error:` lines
   of the container stderr are `BOB_UNAVAILABLE`), the entrypoint copies Bob's stderr to the container stderr as well as to
   `agent.log` (the classifier reads the container stderr), the stub and the fixtures use the real shapes. Docs:
   `agent-containers.md` 7.2.2 and 7.5.4, `implementation.md` 13.3.1 and WP7.3, `plan.md` section 2. **Still unverified**
   (WP7.3 / phase 8 with a real run, fallback: an unknown final event is a workload failure, `implementation.md` risk
   table): the real exit code of a limit, whether a failure ever appears as an event, the exact `Error:` texts of a
   network failure, the unit of `session_costs`, a symlinked `~/.bob/skills`, and the whole stream of a real task.
8. **Bob outage handling and streak tracking.** Every `BOB_UNAVAILABLE` pauses the dispatcher for `bob.outage-pause` (15m)
   and increments the global counter `bob_unavailable_streak` in `sync_state`, but **no alert issue is opened** and no
   `alert_raised` event is written by the supervisor. **RESOLVED 2026-12-02 (owner decision):** Opening the alert issue
   and writing `alert_raised` is deferred to Phase 4 (WP3.5/Phase 4 central alerting engine with GitHubGateway reading
   `bob_unavailable_streak >= 3`). The per-job cap on free retries was removed entirely, allowing unlimited `BOB_UNAVAILABLE`
   retries without consuming attempts. Docs (`agent-containers.md` 7.5.1 and 7.5.4) and code (`ContainerSupervisor`,
   `BobOutcomeClassifier`, `Facts`) aligned.
9. **Job directory kept after success**; only the worktree and intake repository are removed. Failed jobs keep all three
   for `retention.failed-worktree`. A retried job gets a fresh job directory (the earlier attempt's logs are deleted at the
   next launch; the events keep the reasons). **RESOLVED 2026-12-02 (owner decisions):** (a) the job directory of a
   `SUCCEEDED` job is kept for the new key `retention.job-logs` (default `14d`, counted from `finished_at`) and deleted by
   the supervisor's retention sweep (`sweepSucceeded`), not by a "phase 6 janitor" (the architecture's janitor is the
   stale-PR janitor); (b) a retry still deletes the earlier attempt's job directory, only the last attempt's logs exist and
   the events keep the reasons; (c) the supervisor sweep owns the pruning now; (d) the disk guard (WP6.3, `jchaosctl gc`)
   may delete job directories of terminal jobs before their window ends, `SUCCEEDED` first, then `FAILED`, oldest first
   (docs only, the code is WP6.3). Docs: `configuration-and-operations.md` 10.1 (new key), `workspaces-and-git.md` 9
   (new bullet, disk guard bullet), `agent-containers.md` 7.5.3 and 7.5.4, `daemon-design.md` 3.4.3 step 5,
   `implementation.md` WP6.3. Code: `JchaosConfig.Retention.jobLogs`, `JchaosConfigValidator`, `ContainerSupervisor`; tests:
   `JchaosConfigTest` (default, override, validator) and `ContainerSupervisorTest` (+1).
10. **Schema bounds** (table above) are a contract change to `result.schema.json`; they bound what the daemon stores and
    shows, and are validated before anything is read from the agent.
11. **Agent files are read only through `UntrustedFiles`** (no symlinks, size checked before reading) and the daemon's
    evidence files are replaced, not written through, so a link planted in `/job` is never followed (both tested).
12. **`tick()` is not scheduled.** The scheduler starts `halted` and the dispatcher of phase 3 owns the loop; `launch`
    and `tick` are plain methods. A launch whose `job.json` is invalid throws `IllegalArgumentException` and leaves the job
    `QUEUED` (a dispatcher bug, not a job failure).
13. **Daily statistics use the UTC date** of the injected clock.
14. **A reap that throws leaves the job `RUNNING`** and is repeated by the next tick (every step is idempotent); the failure
    is logged by exception class only.
15. **Mirror hygiene: intake refs and mirror gc (D8, RESOLVED 2026-12-02, owner decisions).** Facts: the ref
    `refs/jchaos/intake/<job_id>` exists only for a `SUCCEEDED` `author` or `fix` job (a valid result always ends in
    `SUCCEEDED`) and is the only anchor of the harvested commits between the harvest and the push; after the push and the
    next `fetchOrigin`, `refs/remotes/origin/<branch>` is the source of truth. (a) The ref is deleted **with the job
    directory**: `sweepSucceeded` deletes it before `jobs/<job_id>/` (after `retention.job-logs`), only while the directory
    still exists, so git runs once per job and not on every tick for every old job. The disk guard does the same when it
    prunes a job directory early (WP6.3). WP4.5 **may** delete it earlier after a verified push; it need not.
    (b) No contract change: `IntakeRepository.deleteMirrorRef(jobId)` (`git update-ref -d` under the mirror lock,
    idempotent, job id checked as a ULID, no-op without a mirror); `MirrorManager` is unchanged. (c) The daemon never
    prunes the mirror on its own (`gc.auto=0` stays). The **last step of the disk guard and of `jchaosctl gc` runs
    `git gc --prune=30.days.ago`** under the mirror lock while no job is `RUNNING` (30 days exceed `retention.job-logs`
    14d and `retention.failed-worktree` 3d, so no user of the alternates loses an object). Code in WP6.3, none now.
    Deleting a ref frees no disk until that gc. (d) `requeue` (`LOST`/`INTERRUPTED`) and `sweepFailed` also delete the
    stale ref of an earlier reap that was interrupted after the fetch. The recovery pass deletes every
    `refs/jchaos/intake/*` whose job row is missing or whose job is not `SUCCEEDED` (docs now, code in WP6.1, which needs a
    listing method on `IntakeRepository`). (e) The disk guard's early pruning of failed workspaces was documented by D3 and
    stays WP6.3; the guard removes the intake repository with the worktree and the intake ref with the job directory.
    Docs: `workspaces-and-git.md` 9 (new "Intake refs" bullet, the gc sentence, the disk guard bullet), 9.1 rule 2, 9.2
    item 6; `agent-containers.md` 7.5.4 (reaping, `SUCCEEDED`, lost jobs, retention sweep); `daemon-design.md` 3.4.3 step 5;
    `configuration-and-operations.md` 10.1 (`retention.job-logs`); `implementation.md` WP4.5, WP6.1, WP6.3. Code:
    `IntakeRepository.deleteMirrorRef`, `ContainerSupervisor` (`requeue`, `sweepFailed`, `sweepSucceeded`,
    `removeIntakeRef`). Tests: `IntakeRepositoryTest` (+3), `ContainerSupervisorTest` (+3). **RESOLVED 2026-12-02 (owner decision):**
    at recovery, if the mirror was re-cloned, any unpushed intake ref for a `SUCCEEDED`/`READY` author or fix job is restored
    by re-fetching from its retained `jobs/<job_id>/result.bundle` (14d); if the bundle is missing or corrupt, the job is
    requeued (attempt not consumed). Docs updated: `daemon-design.md` 3.4.3 step 1 and 3.4.4, `implementation.md` WP6.1/6.2.
    **Verified:** `./mvnw -B -ntp -o verify` BUILD SUCCESS, 615 tests, 0 failures, 0 skipped, no new
    warning; `-Pe2e` (real rootless Podman, the 11 scenarios, which include the failed-job sweep): BUILD SUCCESS, 618 tests.


**Deviations from the documents:** items 4 and 6 (the docs said "mounts skills" and carried `base_sha` from the dispatcher
without saying so) and item 8 ("raises an alert" is only the counter). The docs now say what the code does.

**Not done in phase 2 (and why).**

* **Egress through the proxy is not tested end to end**: it needs the operator's proxy on the internal network. The e2e
  test uses an internal network without a proxy. `CliPodmanClient.checkEgress` and `EgressProxyCheck` have only
  fake-executable tests (`ops/PodmanChecksTest`); WP7.2 verifies them against a real proxy.
  **D4 (resolved 2026-12-02, owner decisions):** `PodmanCheck`, `ImageCheck` and `EgressProxyCheck` exist, are listed by
  `jchaosctl doctor` and run by `DaemonLifecycle.start` after the credentials and before the lock; **a failure of git,
  Podman, image (or its `jchaos.bob-version` label) or egress refuses the start** (exit 1, message `<check>: <reason>`),
  which replaces the "does not dispatch until" wording of the docs. The egress check probes every exact host of
  `proxy.allowed-hosts` (wildcard entries are skipped, D9) and the fixed denied host `example.org` (no new config key). Token scopes and clock skew (and the
  clock check) wait for WP3.1; the docs say so (10.2, 3.4, WP3.1 row). Doc edits: 10.2, 7.2 and 7.2.1, 3.3 and 3.4,
  `observability.md` (a failed egress check raises no alert: the daemon refuses to start, so there is nothing to alert
  from; `doctor` reports it), `implementation.md` rows 2.2 and 3.1. Consequence: with `Restart=on-failure` a proxy or
  Podman outage at boot makes systemd retry the start (set `StartLimit*` in the unit, phase 7). Verified: `./mvnw -B -ntp
  -o verify` BUILD SUCCESS, 599 tests, 0 failures, no new warning (`ops/PodmanChecksTest` 13, `DaemonLifecycleTest` +7);
  on the packaged jar `doctor` lists the three new checks, and the daemon exits 1 with `jchaosd: image: jchaos-agent:x
  is not present` (`-Pe2e` not run: no e2e scenario covers these checks).
* The disk guard's early pruning of failed workspaces and of job directories, with the intake refs and the final
  `git gc --prune=30.days.ago` of the mirror (WP6.3), the recovery pass's sweep of orphan intake refs (WP6.1), the
  optional earlier delete of the intake ref after a verified push (WP4.5), and the stale-PR janitor (phase 4) are later
  work. The deletion of the intake ref with the job directory is done (item 15, D8).
* Marking the candidate `failed` after the last attempt, writing `alert_raised`, and reading `dispatch_paused_until` are
  phase 3 and 4 jobs.
* ~~The dependency vulnerability scan deferred in 5.6 has not been run.~~ **Done 2026-12-02 (D6, section 5.9).** No
  dependency was added in phase 2 (the e2e profile only uses the `build-helper` plugin that was already in the pom).

**Hazards found.** Plain git run by anything on the host inside an agent workspace executes the agent's planted
`core.fsmonitor` (the e2e control proves it): the daemon never runs git there (`GitCommand.forFreshWorkspace` is for
provisioning only, 9.2). The hostile stub scenarios write marker files to `/tmp/jchaos-e2e-hostile` on whatever machine
runs the planted scripts; the e2e test asserts the directory does not exist and removes it.

### 5.9 Dependency vulnerability scan (D6), 2026-12-02

The owner's decisions: **Trivy** is the scanner (installed by the owner, 0.69.3) and the accepted equivalent of the
Mend scan that the security rules name; its databases were downloaded to `~/.cache/trivy` (about 3.3 GB, mostly the Java
index DB; the first and only network use, nothing of the project was sent). The scan is a **gate step, not part of the
build** (the build stays offline): `jchaos/scripts/scan-deps.sh` after `verify`. Findings: CRITICAL fixed or mitigated
within 24 h, HIGH within 30 days (the script exits 1 on both), MEDIUM at the next release cycle (90 days); each is
recorded here with a due date and re-checked at every phase gate. Docs changed with approval: `implementation.md` 13.2
(Dependency hygiene bullet) and 13.7 (Security review row), `security-model.md` section 11 (Dependency hygiene bullet: "in
CI" became "with Trivy at each phase gate and before each deployment"). New file: `scripts/scan-deps.sh`.

```
Command   cd jchaos/daemon && ./mvnw -B -ntp verify
          trivy rootfs --scanners vuln --format json target/quarkus-app        (scripts/scan-deps.sh wraps this)
          trivy fs --scanners vuln --offline-scan pom.xml                      (first run only, cross-check)
Tool      trivy 0.69.3; vulnerability DB updated 2026-12-02T12:55Z, Java DB updated 2026-12-02T01:00Z
Scope     103 jars of target/quarkus-app/lib (runtime classpath; test-scope jars are not packaged), 104 packages in pom.xml
Result    scan 1 (Quarkus 3.40.1.2) and scan 2 (Quarkus 3.40.2, after the bumps): identical
          CRITICAL 0, HIGH 0, MEDIUM 1, LOW 0
          MEDIUM CVE-2026-118259  io.opentelemetry:opentelemetry-api 1.62.0 (lib/main/io.opentelemetry.opentelemetry-api-1.62.0.jar)
                 quadratic CPU consumption in W3C tracestate parsing, CVSS 5.3 (GHSA, AV:N/AC:L/PR:N/UI:N/A:L), fixed in 1.67.0
          scripts/scan-deps.sh: exit 0 (HIGH,CRITICAL); TRIVY_SEVERITY=MEDIUM exits 1; missing trivy or jars exits 2
Scan 3    2026-12-03, Quarkus 4.0.1 (migration, see the RESOLVED bullet): 107 jars, CRITICAL 0, HIGH 0, MEDIUM 0, LOW 0;
          opentelemetry-api 1.67.0; scripts/scan-deps.sh exit 0 with TRIVY_SEVERITY=LOW,MEDIUM,HIGH,CRITICAL too
```

* **The MEDIUM was accepted** until the next Quarkus platform bump (**cleared by the 4.0.1 migration below**); the BOM version was **not overridden** (owner). Path:
  `quarkus-scheduler` -> `quarkus-scheduler-common` -> `opentelemetry-instrumentation-api` 2.28.1 -> `opentelemetry-api`
  1.62.0. Reachability: no OpenTelemetry extension, no HTTP listener, nothing parses a `tracestate` header. **Due
  2027-03-02.** The Quarkus 3.40.2 BOM still has 1.62.0; **4.0.1 has 1.67.0** (clears it).
* **Version check (Maven Central metadata, 2026-12-02).** Up to date: sqlite-jdbc 3.54.1.0, flyway-core 13.13.0,
  json-schema-validator 3.0.9, surefire 3.6.1, enforcer 3.7.0, compiler 3.16.0. **Upgraded now (owner):** Quarkus platform
  3.40.1.2 -> 3.40.2, awaitility 4.3.0 -> 4.4.0, build-helper 3.8.0 -> 3.9.0 (`pom.xml`; the Quarkus comment there is
  updated). Not stable, so not used: assertj 4.0.0-M1 (using 3.27.7), wiremock 4.0.0-beta.44 (3.13.2), resources plugin
  4.0.0-beta-2 (3.5.0), compiler plugin 4.0.0-beta-5.
* **RESOLVED 2026-12-03 (owner decision): migrated to Quarkus 4.0.1.** It is stable (4.0.0.CR1 was the only 4.x when we
  pinned), a major version. The owner chose "migrate now" after a dry run. **Changes:** `pom.xml`
  `quarkus.platform.version` 3.40.2 -> 4.0.1 (the property comment is updated); `jchaos/git/GitBeans.java`: `@DefaultBean`
  (`io.quarkus.arc`, deprecated for removal since 4.0, which `-Xlint:all -Werror` rejects) -> `@Reserve @Priority(0)`
  (`jakarta.enterprise.inject.Reserve`, CDI 5; the ArC javadoc names it as the exact equivalent, so `ProcessRunner` is
  still replaced by the test fakes). Nothing else broke: no config key rename, no removed artifact (`quarkus-junit`,
  `quarkus-picocli`, `quarkus-scheduler`, `quarkus-logging-json`, `quarkus-arc` all resolve), no Flyway/SQLite or picocli
  issue, Java 25 baseline unchanged, `dependencyConvergence` passes (the Quarkus BOM now also ships Jackson 3
  `tools.jackson.*` 3.1.8 beside our `com.fasterxml` 2.21.8; the daemon code uses Jackson 2 only).
  **Result:** `./mvnw -B -ntp verify` 890 tests, 0 failures, BUILD SUCCESS, no compiler warning; `-Pe2e` (real Podman
  5.8.9) 902 tests, 0 failures. **Trivy** (`scripts/scan-deps.sh`, 107 jars of `target/quarkus-app/lib`): **0 findings at
  every severity** (LOW, MEDIUM, HIGH, CRITICAL; exit 0); CVE-2026-118259 is gone because `opentelemetry-api` is 1.67.0.
  **New build log lines (known, harmless):** Quarkus 4 prints `WARN [io.quarkus.maven.dependency] Artifact
  io.github.jiekang.jchaos:jchaos-daemon does not have a defined module name` four times (plus two more lines in the
  Maven `[WARNING]` summary). The owner asked to silence it; an `Automatic-Module-Name` manifest entry does **not** work (Quarkus
  reads the manifest only of jars, not of the `target/classes` directory of the project; verified in
  `ResolvedDependency.computeModuleName` and `FilePathTree.getManifestAttributes`), the only fix is a `module-info.java`,
  which is out of scope for a classpath application. The other build notes (`argLine` without `@{argLine}`, the
  `jdk.internal.module` WARN) are as before 4.0.1.
* **Validation.** `./mvnw -B -ntp verify` (online, fetched the new artifacts) and `-Pe2e test-compile` (build-helper 3.9.0
  runs) green; then `./mvnw -B -ntp -o verify`: BUILD SUCCESS, 601 tests, 0 failures, 0 skipped, no new warning (the one
  Quarkus `argLine` note was there before). The e2e scenarios themselves (real Podman) were not re-run: only the
  build-helper and awaitility versions changed and no e2e code did.
* **Not covered by this scan:** test-scope jars (assertj, wiremock, awaitility, quarkus-junit; not shipped), the Maven
  plugins, the wrapper (checksums are pinned and checked, section 3) and container images (the stub image is test-only;
  the real `Dockerfile.agent` of phase 7 must be scanned with `trivy image` before deployment, security rule 2).

### 5.10 WP3.3 handoff (Dispatcher, command consumer, `jchaosctl` write commands), 2026-12-02

**Commit(s):** none. **Tests:** `cd jchaos/daemon && ./mvnw -B -ntp verify`, 791 run (135 new), 0 failed, BUILD SUCCESS, no
compiler warning.

```
WP 3.3 handoff (dispatch rules 1 to 6, dispatch loop, command-file consumer, jchaosctl write commands)
Files:             main: dispatch/DispatchRules, Dispatcher, LaunchPlanner, DefaultLaunchPlanner (+ package-info);
                   ops/OperatorCommand, CommandFiles, CommandConsumer, DiskGuard;
                   cli/WriteCommand, PauseCommand, ResumeCommand, ScanNowCommand, CancelCommand, GcCommand;
                   JchaosCommand (subcommands), store/SyncKeys (DISPATCH_PAUSED)
                   test: dispatch/DispatchRulesTest (46), dispatch/DispatcherTest (24), ops/OperatorCommandTest (20),
                   ops/CommandConsumerTest (28), cli/WriteCommandsTest (13), cli/JchaosctlTest (+3),
                   ApplicationBootTest (+1, theDispatcherIsWired), fakes/RecordingPodman
Provides:          DispatchRules: isPaused, modeAllows, hasCapacity, bugIsFree, PRIORITY, isDue, ceilingAllows and
                   select(Snapshot), all pure (no clock, store or file system).
                   Dispatcher.tick() (@Scheduled every jchaos.supervisor.interval, SKIP): CommandConsumer.processPending,
                   then ContainerSupervisor.tick, then dispatch(); each step is guarded, an error in one is logged (class
                   name only) and the next still runs. dispatch() returns the ids it started.
                   CommandConsumer.processPending: *.json in name order; .tmp, directories and symlinks ignored; over 64 KiB
                   or not UTF-8 or bad schema -> command_rejected event + move to commands/rejected/; an id that
                   StateReader.commandApplied knows -> file deleted, nothing re-applied; else apply, command_applied event
                   (in the same transaction as the effect where the effect is in the database), delete the file.
                   jchaosctl pause | resume | scan-now | cancel <bug> | gc: atomic .tmp -> .json write (0600, directory
                   0700), prints "queued <command> (<id>)"; pause also creates and resume removes $JCHAOS_HOME/PAUSE;
                   a bad bug id exits 2, an I/O error exits 1 (class name only).
Doc change:        data-formats.md 14.2: new sync_state key `dispatch_paused` ("true"/"false", set by the pause and resume
                   commands). Confirmed 2026-12-03 (owner decision). EventCatalogueTest passes with it.
Deviations:        none from the architecture text. Choices where the text is silent are listed below.
Open questions:   none (all 11 decisions resolved 2026-12-03).
Follow-ups:       author, review, fix and release jobs are selected but DefaultLaunchPlanner does not plan them (it needs
                   the branch, base_sha, head_sha, PR number, feedback files, release version: WP4.5 and phase 5), so they
                   stay QUEUED. release-verify is parsed but rejected ("not supported yet"). DiskGuard.collect only
                   records a disk_guard event (WP6.3). The jchaosctl commands of 10.2 that only read are not written.
```

**Decisions for the owner's review** (the documents are silent or ambiguous; all resolved 2026-12-03):

1. **`release` jobs rank after `review` and before `triage`** in the priority order of rule 4 (the document lists cpu-security,
   fix, review, triage, author). Ties break on the discovery time, the job creation time, then the job id, so the order is
   total and repeatable. **RESOLVED 2026-12-03 (owner decision):** confirmed ranking `cpu-security` -> `fix` -> `review` -> `release` -> `triage` -> `author` with discovery time, creation time, job ID tie-breaking. Docs: `jobs-and-scheduling.md` 5.3 Rule 4.
2. **An unparseable `dispatch_paused_until` counts as paused** (fail closed); `jchaosctl resume` clears it. **RESOLVED 2026-12-03 (owner decision):** confirmed fail-closed pause semantics until cleared by `jchaosctl resume`. Docs: `jobs-and-scheduling.md` 5.3 Rule 1.
3. **Open PRs for rule 6** are the candidates in `pr_open`, `reviewing`, `fixing` or `merging`; authors that run now have no PR
   yet and are not counted, so a pass can start a few authors past the ceiling when it is one below. **RESOLVED 2026-12-03 (owner decision):** confirmed candidate statuses for open PR count; running author jobs are bounded by concurrency cap. Docs: `jobs-and-scheduling.md` 5.3 Rule 6.
4. **A prerequisite takes the `security` flag of its dependents**, transitively (5.3.1), for the priority and for the
   ceiling exemption. **RESOLVED 2026-12-03 (owner decision):** confirmed transitive inheritance. Docs: `jobs-and-scheduling.md` 5.3.1.
5. **The reserved slot (rule 2)** is one slot: while a review or fix runs or waits, `author`, `triage` and `release` cannot take
   the last slot; a running review or fix already is that slot, so the other two are free for any kind. The reserve only
   binds when something that outranks review (a cpu-security item) is queued. **RESOLVED 2026-12-03 (owner decision):** confirmed reserved slot semantics (running review/fix satisfies reservation). Docs: `jobs-and-scheduling.md` 5.3 Rule 2.
6. **`cancel` changes the database only:** non-terminal jobs become `CANCELLED` (events `job_cancelled`), the candidate becomes
   `closed` if it has a PR, otherwise `failed` with `failure_reason = CANCELLED` (event `status_changed`), the containers of
   cancelled running jobs are killed and removed after the transaction. Closing the PR and the issue on GitHub is left to
   the reconciliation of terminal states. A terminal candidate is left as it is; an unknown bug rejects the command. **RESOLVED 2026-12-03 (owner decision):** confirmed DB-only cancellation with async GitHub reconciliation/publication. Docs: `data-formats.md` 14.4.
7. **`scan-now` and `gc` run the action first, then write `command_applied`.** A failure rejects the command (the file goes to
   `rejected/`); a crash between the action and the event repeats the action, which is harmless for both. **RESOLVED 2026-12-03 (owner decision):** confirmed action-first execution then writing `command_applied`. Docs: `data-formats.md` 14.4.
8. **`paused` and `resumed` events are written for the commands only** (`source = command`); the `PAUSE` file has no event
   (14.5 allows `source = file`, but the daemon cannot see who created it). **RESOLVED 2026-12-03 (owner decision):** confirmed events emitted for commands and outage pause, not filesystem file. Docs: `data-formats.md` 14.4/14.5.
9. **Dispatcher runs as soon as the scheduler is resumed** (`DaemonLifecycle`), which is before the recovery pass (phase 6)
   exists. In `stage` mode (the default) only triage jobs can start. Do not switch to production mode before phase 6. **RESOLVED 2026-12-03 (owner decision):** confirmed dispatcher starts with scheduler; stage mode safely runs triage only; production mode reserved for Phase 6. Docs: `daemon-design.md` 3.5.3, `jobs-and-scheduling.md` 5.3 Rule 1.
10. **The command schema is validated by code** (`OperatorCommand.parse`), not by a JSON Schema file; the document of 14.4 is
    the contract and `OperatorCommandTest` pins it (id pattern, `ts` as an offset date-time, the enum, args per command, no
    unknown fields). **RESOLVED 2026-12-03 (owner decision):** confirmed in-code schema validation. Docs: `data-formats.md` 14.4.
11. **Files over 64 KiB, symlinks and non-UTF-8 files** are not trusted: the first and last are rejected, symlinks are ignored.
    The `rejected` event never echoes file content; the id and the command text (at most 40 characters) only when the id is a
    well-formed ULID. **RESOLVED 2026-12-03 (owner decision):** confirmed rejection/ignore bounds and no content echoing in events. Docs: `data-formats.md` 14.4.

### 5.11 WP3.5 handoff (Publication, text templates, alert rules engine, daily report, label mirror, backup path validation), 2026-12-02

1. **Text templates & sanitization (`jchaos.publish.TextSanitizer`, `jchaos.publish.Templates`):**
   * Neutralizes `@mentions` with zero-width space (`@\u200Buser`) to prevent unwanted GitHub notifications.
   * Neutralizes issue numbers (`#\u200B123`) to prevent accidental cross-linking.
   * Neutralizes injected markers (`<!-- jchaos:` replaced with `&lt;!-- jchaos:`) in untrusted summaries or notes.
   * Golden file tests cover candidate issues (discovered, accepted, excluded), daily scan summary (prod and stage mode), control issue, daily report (prod and stage mode), alert issue/comment, backport PR body, and release report/failure markdown templates.
2. **Label mirror & issue lifecycle (`jchaos.publish.LabelMirror`, `Publisher`):**
   * Synchronizes candidate state with GitHub issue labels (`backport`, `status:<status>`, `cpu-security`).
   * SQLite row is always updated first before GitHub issue labels.
   * Closes candidate issue when terminal state is reached (`completed` for `merged`, `not_planned` for `excluded`, `closed`, `failed`).
3. **Alerting engine (`jchaos.ops.AlertEngine`):**
   * Evaluates all automatic alert rules (streak of Bob outages >= 3, scan stalled > 36h, job LOST twice, repeated OOM kills across multiple candidates, candidate CI_UNAVAILABLE, DB rebuilt, missing required repo labels, GitHub unreachable for > 15m, low disk space below guard, release verification failed/conflict, upstream force-push).
   * Idempotently opens or comments on `[jchaos] ALERT` issue and logs `alert_raised` events.
4. **Daily report generator (`jchaos.ops.DailyReportGenerator`):**
   * Computes comprehensive 24-hour operational metrics across scans, jobs, outcomes, crash/OOM counts, PRs, CI retriggers, Bob resource usage (tokens, cost, turns), queue depth, and release activity.
5. **Backup path validation & retention (`jchaos.ops.BackupService`):**
   * Validates backup destinations resolve strictly within `$JCHAOS_HOME/backups/`, rejecting symlinks and `..` traversals.
   * Retains at most 7 newest backup files (`KEEP_COPIES = 7`).

### 5.12 WP3.6 handoff (Stage integration and e2e tests, phase 3 acceptance), 2026-12-02

Only tests, the stub `bob` and `StubBobTest` changed. **No production code was touched.**

1. **What proves what** (the five criteria of 13.6, phase 3):

   | Criterion | Test |
   |-----------|------|
   | One candidate per upstream commit; every commit gets a `triage` job; only triage ran | `StageAcceptance.oneCandidatePerUpstreamCommit`, `.everyCandidateHasOneTriageJobAndNothingElseRuns` |
   | Verdicts (`ACCEPT`/`EXCLUDE`) and `security` flags recorded, issues, `status:staged`/`status:excluded`/`cpu-security` labels, closed excluded issue | `.verdictsAndSecurityFlagsAreRecorded`, `.verdictsAndSecurityFlagsArePublished` |
   | `[stage] [jchaos] Daily scan <date>` issue, control issue, daily report comment | `.dailySummaryIsPosted` |
   | Only ledger writes reach WireMock (a regex allowlist of five patterns; no `/git/`, `/merges`, `/reviews`, `/tags`, no unrouted request) | `.onlyLedgerWritesReachGitHub` |
   | `stage_blocked` is 0 | `.stageBlockedIsZero` |

   `StageAcceptance.verify(world)` runs all of them. Two tests call it: `jchaos.stage.StageLifecycleTest` (in process, the
   containers are `ScriptedTriagePodman`, a client that writes the result the stub `bob` would write; also: a second scan makes
   nothing new, a new commit makes exactly one candidate and one triage job, a second commit of one bug is a
   `duplicate_bug_commit` and no candidate) and `jchaos.e2e.stage.StageE2eTest` (rootless Podman, the stub image, `-Pe2e`).
2. **Triple-layer refusal** (`jchaos.stage.StageRefusalTest`, three `@Nested` classes, 12 tests; architecture 3.5.4). Each layer
   is tested with the other two out of the way:
   * **Watcher:** its gateway is a *production-mode* gateway (so the gateway cannot be what refuses). Control: the same
     accepted triage is `queued` in production mode and `staged` in stage mode. In stage, candidates in eight statuses stay as
     they are over five ticks, no non-triage job and no `status_changed` event appears, and a recording proxy shows the watcher
     called no code-write method of the gateway.
   * **Dispatcher:** no gateway at all, a planner that plans *every* kind. In stage only the triage job is launched, author,
     review, fix and release stay `QUEUED` (also with 48 of them queued and several ticks). Controls: production launches
     author, fix and triage; `DispatchRules.modeAllows` is checked for every `JobKind` in both modes.
   * **Gateway:** `DefaultGitHubGateway` called directly. A table covers all 10 `GatewayOperation.Category.CODE` operations (a
     test fails if the enum gains one that the table lacks); each throws `StageModeException` with the right operation,
     appends a `stage_blocked` event (`operation`, bug id) and sends **no HTTP request**. Control: in production mode the same
     calls do not throw `StageModeException` (they throw `UnsupportedOperationException`, WP4.1). Reads and the five ledger
     writes still work in stage mode.
3. **Harness** (`src/test/java/jchaos/stage/`): `StageWorld` wires the real store, mirror, scanner, watcher, dispatcher,
   supervisor, publication loop and gateway over local bare repositories; `FakeGitHub` is a stateful WireMock model of the
   ledger endpoints and records every request. `jchaos.scan.TestSchedulers` builds a `DailyScheduler` outside CDI. The fixture
   upstream has four commits after `scan.since` (3 bug ids and 1 without), so the expected scan is 4 scanned, 3 candidates,
   1 skipped.
4. **Stub `bob`** (`jchaos/docker/stub/bob`): two new triage scenarios, chosen by bug id like the others: `JDK-9000013` answers
   `EXCLUDE`, `JDK-9000014` answers `ACCEPT` with `security: true`; every other bug still answers `ACCEPT`, `security: false`.
   `StubBobTest` covers them. **An existing `jchaos-agent:stub` image is stale**: `StageE2eTest` rebuilds it in `@BeforeAll`
   (cached layers make that cheap); `PhaseTwoScenariosTest` builds only when the image is missing, so run
   `podman build -q -f docker/Dockerfile.stub -t jchaos-agent:stub .` from `jchaos/` after pulling this change.
5. **Gaps found, for the owner:**
   * ~~**Nothing in the daemon calls `Publisher` after `LedgerWatcher` changes a candidate.** `LedgerWatcher` only writes
     SQLite; `Publisher`, `LabelMirror` and `DailyReportGenerator` are called by tests only, and so is the creation of the
     control issue and of the daily scan issue.~~ **Resolved 2026-12-03 (owner decisions), new WP3.7 "Daemon wiring of
     publication".** The docs contradicted each other (4.4 step 5 put "publish" in the watch cycle, 3.2 said the watcher has
     no side effects beyond SQLite, daily-scan said the Daily Scheduler publishes); `ensureLabel` and
     `AlertEngine.evaluateAll` were never called either. Decisions:
     1. **Where:** a new `jchaos.publish.PublicationLoop` with its own `@Scheduled(every = "{jchaos.watch.interval}",
        concurrentExecution = SKIP)` tick. A reconciler: per candidate a digest of title, body, labels and open or closed
        state is kept in `sync_state` as `published:<bug_id>`; a pass calls GitHub only for the difference, SQLite row first,
        GitHub second, signature last, so a crash is repaired by the next pass. The watcher stays pure DB logic.
     2. **Daily summary and report:** the summary issue (`[jchaos] Daily scan <UTC date>`, shared by the scans of one UTC
        date, first body stays) is posted right after each completed scan (`summarised_scan`), with the counts of that
        moment (so the candidates are still "triage pending"). The report is for the PREVIOUS UTC day, posted as a comment on
        that day's summary issue by the first pass after 00:00 UTC (`last_report_date`); after downtime over several
        midnights only the latest missed day is reported; the first pass ever posts none. Next release tag and date in the
        summary stay empty until phase 5.
     3. **Startup and failure:** `DaemonLifecycle.start()` calls `publicationLoop.bootstrap()` (missing labels and the
        control issue) before `scheduler.resume()`. An unreachable GitHub never refuses the start (WARN, the loop retries
        the idempotent bootstrap every pass). A pass in which every call failed records `sync_state.github_unreachable_since`
        and one `github_unreachable` event per outage; the first pass with a successful call clears the key. One failing
        candidate does not block the others; a pass stops after 3 consecutive failed calls or at a rate limit
        (`rate_limited` event with `reset_at`).
     4. **Alerts:** a separate `ops/AlertTick`, `@Scheduled(every = "5m")` (a constant, no new setting), calls
        `AlertEngine.evaluateAll`, independent of the publication loop. `AlertEngine` now dedupes by key (in memory and
        against earlier `alert_raised` events with a `dedupe` field), reads the outage from `github_unreachable_since`,
        and no longer re-raises its own `force_push_detected` alert (it ignores events that have an `issue` field).
     5. **Work package:** WP3.7 in `implementation.md` 13.6 (phase 3); WP3.6 and the phase 3 acceptance text now require
        the stage integration to drive the real loop.
     Also fixed on the way: `DailyReportGenerator` counted events from 00:00 with no upper bound and read the OLDEST N events
     (`eventsByType(type, 0, 500)`); it now uses `[00:00, 24:00)` through the new `StateReader.countEvents(type, since, until)`
     and `eventsBetween(type, since, until)`, and a GitHub error propagates so the loop retries.
     Docs: `state-model.md` (4.2, 4.3, 4.4 step 5, new 4.4.1), `daemon-design.md` (3.1.1, 3.2, 3.4.3, 3.4.4),
     `daily-scan.md`, `observability.md`, `data-formats.md` (14.2 keys `published:<bug_id>`, `summarised_scan`,
     `last_report_date`, `github_unreachable_since`; `github_unreachable`, `alert_raised`), `implementation.md`.
     Code: `publish/PublicationLoop`, `ops/AlertTick`, `ops/DaemonLifecycle`, `ops/AlertEngine`, `ops/DailyReportGenerator`,
     `store/{SyncKeys,StateReader,SqlReader}`. Tests: `PublicationLoopTest` (15), `AlertTickTest`, `DaemonLifecycleTest`
     (bootstrap, unreachable GitHub), `AlertEngineTest`, `DailyReportGeneratorTest`, `EventCatalogueTest`. `StageWorld` no
     longer holds a `Publisher` or a report generator: it builds the `PublicationLoop` and calls `bootstrap()` and `tick()`
     (`publish()`), moves the loop's clock one UTC day for the report (`nextUtcDay()`), and `StageAcceptance` gained
     `publicationIsSettled` (a further pass writes nothing). So "verdicts and flags are published" is now proven through the
     daemon's own publisher. `./mvnw -B -ntp verify`: 890 tests, 0 failures, no compiler warning; `StageE2eTest` (`-Pe2e`,
     rootless Podman) passes.
     **Follow-ups from this change (resolved or tracked 2026-12-03, owner decision: (a) fixed, (b) to (e) see the end of this
     paragraph):** (a) `AlertEngine.checkReleaseAlerts` reads `eventsByType(..., 0, 10)`, the oldest 10
     events, so it goes blind after ten release events (use `eventsBetween`/a recent-window read); (b) the stale-PR janitor is
     not run by any loop (phase 4/5 owns it); (c) next release tag and date in the daily summary are `Optional.empty()` until
     phase 5; (d) the e2e run crosses no midnight check: `StageE2eTest` runs on the system clock, so a run that spans 00:00 UTC
     would split the day's events; (e) the `jchaos.watch.interval` is the only knob of the publication pass: if GitHub
     latency makes a pass longer than the interval, `concurrentExecution = SKIP` drops ticks silently.
     **Outcome (2026-12-03, owner decisions):** (a) **fixed**: `AlertEngine.checkReleaseAlerts` now reads every
     `verification_failed` and `tag_conflict` event page by page (`allEventsOfType`, 500 per page, oldest first); no
     watermark was needed because `raiseAlert` already dedupes by the event id, so an event alerted on earlier raises
     nothing; tests `releaseAlertsSeeEventsBeyondTheOldestTen` (12 events, re-evaluation and restart raise nothing) and
     `releaseAlertsReadEveryPageOfEvents` (501 events). The same oldest-N read in `checkDbRebuilt` (0, 10),
     `checkRepeatedOom` (0, 500) and `checkUpstreamForcePush` (0, 500) was **fixed 2026-12-03 (owner decision)** the same
     way (`allEventsOfType`; `raiseAlert` dedupes by key, so a re-run raises nothing); tests
     `dbRebuiltSeesAnEventBeyondTheOldestTen`, `repeatedOomSeesCrashesBeyondTheOldestFiveHundred` and
     `upstreamForcePushSeesAnEventBeyondTheOldestFiveHundred` (they fail on the old reads). A grep of `AlertEngine` shows
     no other oldest-N read (`recordedInEvents` already pages). (b) the janitor loop: tracked in WP4.5; (d) **done
     2026-12-03**: `StageE2eTest` runs on a fixed clock (midday UTC); WP4.7 does the same;
     (e) **done 2026-12-03**: `PublicationLoop` has scheduler identity `publication-loop` and observes
     `io.quarkus.scheduler.SkippedExecution`; each skipped tick logs one WARN with the seconds the running pass has taken
     (test `aTickSkippedWhileAPassRunsIsLoggedAtWarnWithTheDurationOfThatPass`); (c) stays with phase 5. Details in `implementation.md`
     13.6 and `plan.md` section 5.
   * **The watcher has no T2 to T9 logic yet (WP4.3).** The watcher-layer test can pin what stage mode guarantees (no
     non-triage jobs, no promotion of `staged`, no code call) but has no production-mode control for those transitions. When
     WP4.3 lands, add the control and keep these tests green.
   * `DefaultLaunchPlanner` plans only triage (5.10), which is a second reason why the dispatcher layer test uses its own
     plan-everything planner.
6. **Result:** `./mvnw -B -ntp verify`: 867 tests, `./mvnw -B -ntp verify -Pe2e`: 879 tests (the 11 `PhaseTwoScenariosTest`
   scenarios and the `StageE2eTest` scenario run with real rootless Podman), 0 failures, no compiler warning.

### 5.13 Phase 4 handoff (WP4.1 to WP4.7: Production pipeline), 2026-12-03

**Commit(s):** none. **Tests:** `cd jchaos/daemon && ./mvnw -B -ntp verify`, 967 run (979 with `-Pe2e`), 0 failed, BUILD SUCCESS, no compiler warning.

```
WP 4.1 to WP 4.7 handoff (Production pipeline, merge gate, merge train, triggers, prereqs, result processing)
Files:             main: github/DefaultGitHubGateway (write operations, PRs, reviews, merges, runs, jobs, logs);
                   watch/prereq/{PrerequisiteGraph, PrerequisiteService, PrerequisiteResolution};
                   watch/triggers/{T2AuthorTrigger, T4ReviewTrigger, T5FixReviewTrigger, T7MergeDriftTrigger,
                   T8CiFailureTrigger, T11ApproveTrigger, T12MergeTrigger, T14CiUnavailableTrigger};
                   watch/StateMachine; gate/{CiTracker, MergeGate}; gate/train/MergeTrain;
                   pr/{ResultProcessor, Janitor}; watch/LedgerWatcher (wired with production loops)
                   test: github/GitHubGatewayTest (30), watch/prereq/PrerequisiteGraphTest (6),
                   watch/prereq/PrerequisiteServiceTest (9), watch/TriggersTest (9), watch/StateMachineTest (12),
                   gate/CiTrackerTest (2), gate/MergeGateTest (4), gate/train/MergeTrainTest (2),
                   pr/ResultProcessorTest (2), pr/JanitorTest (1), prod/ProductionPipelineTest (6)
Provides:          WP4.1: Gateway code writes (pushBranch/pushTag with allowlist, ensurePull, updatePull, closePull,
                   postReview with COMMENT, mergePull with squash commit message, updateBranch, empty retrigger commit,
                   workflowRuns, workflowJobs, jobLog).
                   WP4.2: Prerequisite graph, dependency cascades, auto-discovery of prereqs, cycle & depth validation.
                   WP4.3: Pure trigger functions T2, T4, T5, T7, T8, T11, T12, T14 and StateMachine transitions.
                   WP4.4: CI tracking by head_sha, Merge Gate G1-G5, retrigger timers (start-timeout, timeout).
                   WP4.5: ResultProcessor (intake repository verification, pre-push path checks, PR opening, review
                   handling, fix handling, CANNOT_BACKPORT paths, attempt ceilings) and Janitor (stale PR closing).
                   WP4.6: MergeTrain (serialized queue order, version-bump priority, update-branch, squash merge).
                   WP4.7: ProductionPipelineTest covering all 6 Phase 4 acceptance criteria on a mutable clock.
```

1. **Acceptance criteria verified (`ProductionPipelineTest`):**
   * **Happy path:** Candidate progresses from `QUEUED` -> `AUTHOR` -> `REVIEWING` -> `APPROVE` -> G1-G5 -> squash-merged on `master` with standard OpenJDK commit message format -> issue closed with `COMPLETED`.
   * **Fix loop:** Review `REQUEST_CHANGES` -> `FIXING` -> fix job `READY` -> re-review `APPROVE` -> merged.
   * **Prerequisites:** `CANNOT_BACKPORT` auto-discovers missing prereq, transitions candidate to `BLOCKED`, advances prereq to `MERGED`, which automatically cascades promotion of the blocked candidate back to `QUEUED` without consuming an author attempt.
   * **Flaky CI / CI_UNRELATED:** Failing CI run triggers fix job which diagnoses `CI_UNRELATED` -> daemon pushes empty retrigger commit -> new CI run passes -> merged.
   * **CI timeout / CI_UNAVAILABLE:** CI run that never starts within `ci.start-timeout` retriggers until `limits.max-ci-retriggers` is exhausted, then transitions to `FAILED` with `CI_UNAVAILABLE`.
   * **Cycle/Depth detection:** Prerequisite cycle fails the candidate cleanly with `cycle detected`.

---

### 5.14 Phase 5 handoff (WP5.2, WP5.3, WP5.5: Release), 2026-12-03

**Commit(s):** none. **Tests:** covered in the 967 verify suite (and 979 with `-Pe2e`).

```
WP 5.2, WP 5.3, WP 5.5 handoff (Version bump, release orchestration, release e2e)
Files:             main: release/bump/{VersionBumpService, VersionNumbers, T13VersionBumpTrigger};
                   release/ReleaseOrchestrator
                   test: release/bump/VersionNumbersTest (4), release/bump/T13VersionBumpTriggerTest (3),
                   release/ReleaseOrchestratorTest (6)
Provides:          WP5.2: VersionBumpService (reads and modifies make/autoconf/version-numbers, opens release-prep/* PR
                   release.version-bump-days before release date, sets release_bump:<tag> state, receives top priority on merge train).
                   WP5.3: ReleaseOrchestrator (trigger T9, cuts release/<tag>-<short-sha> branch at base_sha, dispatches release job,
                   awaits parallel release CI run, tags commit only on double success, creates annotated tag with first 50 backports,
                   posts [jchaos] Release report or [jchaos] Release Failure issue, checks tag_conflict, validates release-verify command).
                   WP5.5: ReleaseOrchestratorTest covering single due, multiple due (missed entries), failing release job,
                   failing release CI, ref conflicts, and operator release-verify.
```

---

### 5.15 Phase 6 handoff (WP6.1 to WP6.4: Recovery hardening), 2026-12-03

**Commit(s):** none. **Tests:** see 2 for the totals.

```
WP 6.1 handoff (Recovery pass steps 1 to 5 and 7)
Files:             main: recovery/{RecoveryPass, RecoveryReport, DatabaseRecovery, package-info}
                    supervisor/ContainerSupervisor (recover, restoreIntakeRefs, sweepOrphans)
                    git/{IntakeRepository.listIntakeRefs/restoreIntoMirror, MirrorManager.gc, GitMirrorManager.gc}
                    store/JobPatch (clearFinishedAt, clearResultJson)
                    ops/DaemonLifecycle (calls DatabaseRecovery, then RecoveryPass, then resumes the scheduler)
                  test: recovery/{RecoveryWorld (fixture), RecoveryPassTest (9), DatabaseRecoveryTest (3)},
                    supervisor/{SupervisorRecoveryTest (12), FakePodman (now public)}, ops/DaemonLifecycleTest (+1)
Provides:          RecoveryPass.run(rebooted, bootstrap): repair_git, check_sqlite, harvest_results,
                    reattach_or_requeue, reset_workspaces, reconcile_github (WP6.2: GitHubReconciler; was a SKIPPED placeholder), release_dispatcher.
                    One recovery_pass event with the per-step result and counts. A failing step is logged as FAILED and
                    does not stop the later steps.
Requires:          (done in WP6.2) the reconciler runs in step 6.
Decisions:         see below.
Open items:        see section 7 and below.
```

WP6.1 decisions and deviations (for the owner to review):

1. **Move-aside uses a marker file.** `DatabaseRecovery.moveAsideIfUnusable` runs before the store opens: an unusable
   `state.db` (and `-wal`, `-shm`) goes to `state.db.corrupt-<epoch>*`, and `state.db.rebuild-pending` is written. After
   recovery step 2 `DatabaseRecovery.rebuildCandidates` rebuilds `candidates` from the `jchaos:v1` markers (backport
   issues, labels, open PRs), emits `db_rebuilt` (the alert rule of WP3.5 already reads it) and removes the marker.
   A crash between the two keeps the marker, so the rebuild is retried.
2. **Step 3 harvests in both modes.** Finished containers whose result the daemon never read are harvested at boot
   whatever the mode. Only the reconciliation (WP6.2) skips restricted rows in stage mode.
3. **Bootstrap through a `Runnable`.** `DaemonLifecycle.start()` hands the publication bootstrap to `RecoveryPass.run`,
   which runs it as step 7 together with one janitor pass in production mode and the reset of `ISSUES_WATERMARK`,
   `ISSUES_ETAG` and `PRS_ETAG`. If no `RecoveryPass` is injected (unit tests) the bootstrap runs directly.
4. **Intake refs.** A SUCCEEDED author or fix job whose `refs/jchaos/intake/<job>` is missing is restored from
   `jobs/<id>/result.bundle`. A missing or corrupt bundle requeues the job without consuming an attempt. Orphan intake
   refs (no job row, or job not SUCCEEDED) are deleted by `sweepOrphans`.
5. **New `MirrorManager.gc()`** (`git gc --prune=30.days.ago`), used by WP6.3. `PrerequisiteServiceTest.FakeMirror` got the stub.

```
WP 6.2 handoff (GitHub reconciliation) -- STATE: DONE, VERIFIED (1020 tests green)
Files (main):      recovery/reconcile/{ReconcileRow (20 rows; number(), restricted(), wire()), ReconcileReport,
                     GitHubReconciler (@ApplicationScoped; ctor: StateStore, GitHubGateway, ContainerSupervisor,
                     ResultProcessor, Publisher, LabelMirror, ReleaseOrchestrator, VersionBumpService, AlertEngine,
                     JchaosConfig)}
                   recovery/RecoveryPass (7th ctor parameter GitHubReconciler; step 6 runs reconcile(); adds
                     reconcile_actions and reconcile_failures to the recovery_pass counts)
                   pr/ResultProcessor (public processCandidate, branchFor, recordMerged, recordReviewPosted,
                     recordedPushOf, requeueForStaleBranch)
                   gate/train/MergeTrain (performMerge now calls resultProcessor.recordMerged)
                   release/ReleaseOrchestrator (public completeCut, reconcileTag; performTagging checks the remote tag
                     first and now calls mirror.createAnnotatedTag; onRemoteTag)
                   release/bump/VersionBumpService (public completeBump; private openBumpPr)
Files (test):      fakes/RecordingGitHubGateway (pulls(), seedIssue/seedPull/seedReview, real reviews(pr),
                     pushBranch ALREADY_PRESENT/REMOTE_DIFFERS, postReview dedupe by login+head)
                   recovery/{RecoveryWorld (fields releases, bumps, reconciler; ctor with config overrides),
                     RecoveryPassTest (passes world.reconciler; clean start expects RECONCILE_GITHUB = OK)}
                   ops/DaemonLifecycleTest (anonymous RecoveryPass takes 7 nulls)
                   recovery/reconcile/GitHubReconcilerTest (NEW, about 30 tests: one per row, variants for 1, 13, 19,
                     stage-mode skip, idempotent second run)
Verified:          2026-12-03: test-compile clean (-Xlint:all -Werror); GitHubReconcilerTest (27), RecoveryPassTest (10),
                    DaemonLifecycleTest (19) green with no code fix needed; full `./mvnw -B -ntp -o verify`: BUILD
                    SUCCESS, 1020 tests, 0 failures. No regression from the fake gateway change, the createAnnotatedTag
                    call or the MergeTrain refactor.
Added at verify:   RecoveryPassTest.theReconciliationActionsAreCountedInTheRecoveryEvent (a candidate without an issue:
                    step result "repaired", reconcile_actions=1, reconcile_failures=0) and reconcile_actions=0 /
                    reconcile_failures=0 asserted in the clean-start test.
Requires next:     WP6.3 (below). Record the WP6.2 decisions in section 7 when phase 6 is finalized.
```

WP6.2 decisions and deviations (for the owner to review; the code compiles and the tests pass):

1. **Rows 1 to 4 run through `ResultProcessor.processCandidate`** (extracted from `processCompletedJobs`). Row 4 (remote branch
   exists with other content) requeues the SUCCEEDED job as QUEUED with a `job_queued` event (reason `stale_remote_branch`),
   no attempt consumed; `branchFor` then adds the suffix `-r<n>` (n = count of such events).
2. **A merged PR is recognised in every state that has a PR**, because `MergeTrain` never sets `MERGING` (it merges from
   REVIEWING or PR_OPEN). `ResultProcessor.recordMerged` is shared by the train and the reconciler.
3. **`review_posted` is now emitted** (`branch`, `pr`, `head_sha`), once per job, after `postReview`.
4. **The `CI_UNRELATED` retrigger guard uses the job's recorded `push_branch` intent** (`recordedPushOf`) instead of "the head
   the job started from", which is not stored. `Candidate` has no `head_sha` column.
5. **Phase 5 gap fixed:** `ReleaseOrchestrator` never created the local annotated tag, yet the real `pushTag` pushes
   `refs/tags/<name>` from the mirror. `performTagging` now calls `mirror.createAnnotatedTag(tag, baseSha, tagMessage)`.
6. **`VersionBumpService.completeBump`** leaves a lost bump commit to trigger T13, which recomputes it.
7. **Row 12** (release branch exists elsewhere) raises an alert (`release_branch_conflict`) and keeps the intent open.
   Row 13 and the tag conflict case emit `tag_conflict`; the alert comes from the existing event rule.
8. **Stage mode skips the restricted rows**; rows 5, 6 and 20 (issue and labels) run in both modes.
9. **`closeResolvedIntents`** writes `intent_done` (result `reconciled`) for `push_branch`, `push_tag` and `ensure_pull`
   intents whose object now exists.
10. **Tests use `RecordingGitHubGateway`, not WireMock** (the in-process fake already stands in for GitHub in Phases 4 and 5).

```
WP 6.3 handoff (Graceful shutdown, backups, disk guard) -- STATE: DONE, VERIFIED (1055 tests green, `verify`)
Files:             ContainerSupervisor.drain / Drained, DaemonLifecycle.stop, BackupService.backupIfDue / scheduledBackup,
                   DiskGuard (collect, removalOrder, pruneCcache, scheduledCheck). `jchaosctl gc` (GcCommand ->
                   CommandConsumer GC -> DiskGuard.collect()) was wired in WP3.3 and now does the real collection.
Tests:             GracefulShutdownTest (8), DaemonLifecycleTest (+3), BackupServiceTest (+8), DiskGuardTest (16, incl.
                   gc through CommandConsumer). `verify -Pe2e` was not re-run for WP6.3.

WP6.3 decisions and deviations (for the owner to review):
1. **drain(grace)**: sets a `draining` flag (launch returns NOT_QUEUED; cleared by `recover()` so a restart in the same
   JVM launches again), then loops `tick()` (which keeps reaping finished containers and processing their results)
   until no job is RUNNING or the grace is over (real time via System.nanoTime, 1 s poll), then kills and removes the
   rest. Each becomes INTERRUPTED (container_id and lease cleared, attempt unchanged, FULL durability) with a
   `job_interrupted` event (`reason: shutdown`). The next start's recovery requeues them without consuming an attempt.
   The job directory and worktree are left for that recovery pass.
2. **DaemonLifecycle.stop()**: pauses the scheduler (a failure to pause is logged and the drain still runs), drains for
   `shutdown.grace`, then always appends `daemon_stopped` and releases the lock, also if the drain failed.
3. **Backups**: `BackupService.scheduledBackup` runs hourly and calls `backupIfDue()`: a backup is made when the newest
   `*.bak` in `backups/` (by modification time) is older than 24 h or none exists. Rotation keeps 7 (already there).
   A failure is logged and retried an hour later. No new SyncKeys constant.
4. **DiskGuard.collect** acts regardless of retention and not only under disk pressure; the order is (1) worktrees plus
   intake repositories of SUCCEEDED and FAILED jobs (a FAILED job's `worktree_path` is cleared), (2) job directories,
   SUCCEEDED oldest first then FAILED oldest first (by `finished_at`), each author/fix job's intake ref first, (3) ccache
   pruned oldest-file-first to `limits.ccache-gb`, (4) `mirror.gc()` only while no job is RUNNING. One `disk_guard`
   event with `free_gb`, `source`, `worktrees`, `job_directories`, `ccache_bytes`, `mirror_gc`. A failing job or step is
   logged and does not stop the others. **Deviation:** a SUCCEEDED author/fix job whose candidate is still AUTHORING /
   FIXING and whose job is the latest of its kind keeps its directory and intake ref: the result is not processed
   yet and they are the only anchor of the harvested commits. Not in the docs.
5. **Trigger**: besides `jchaosctl gc` (source `command`), `DiskGuard.scheduledCheck` runs every 5 minutes and collects
   (source `low_space`) when the free space is below `limits.min-free-gb`. Not in the docs; the Dispatcher still does not
   refuse to start jobs below that limit (follow-up, as noted in section 9).
6. The 2-arg `DiskGuard(StateStore, MirrorManager)` constructor stays (used by tests); such a guard only records the
   free space. The CDI constructor is the 4-arg one (adds `IntakeRepository`, `JchaosConfig`).
```

```
WP 6.4 handoff (Kill-and-restart test) -- STATE: DONE, VERIFIED (1055 tests with `verify`, 1103 with `verify -Pe2e`)
Files (tests):     src/e2e/java/jchaos/e2e/recovery/: SimulatedCrash, CrashingGateway, KillAndRestartE2eTest.
                   RecoveryWorld (src/test) got a constructor that takes the gateway and a `watcher` (LedgerWatcher with
                   CiTracker, MergeGate and MergeTrain), built again by restart().
Files (main):      ResultProcessor.finishMerged (split from recordMerged), GitHubReconciler.reconcileMergeAftermath,
                   ReleaseOrchestrator.finishTagged / performFailure (order of the steps).
Tests:             KillAndRestartE2eTest (36 = 1 reference + 1 random + 34 dynamic: before and after each of the 17 calls
                   that change GitHub in the run). Run time about 20 s.

What the test does: one run of the production pipeline and a scheduled release (watcher tick loop over a RecoveryWorld):
queued candidate, author, push, PR, review with REQUEST_CHANGES, fix, push, review APPROVE, CI, merge by the train, then the
clock moves to the release date: cut, release job, CI, tag, report issue. The agents and the CI are outside the daemon (the
test completes the queued jobs and reports CI for each pushed branch), driven by state only, so the same loop resumes after
a restart. `RecoveryPass.run` runs at every start.
Kill points:       `CrashingGateway` throws `SimulatedCrash` (an Error, so no `catch (Exception)` of the daemon swallows it)
                   BEFORE or AFTER any call that writes to GitHub. (a) systematic: every call that changed GitHub in the
                   uninterrupted run, both phases; (b) random: 16 runs (seed `jchaos.e2e.seed`, default 20261204; count
                   `jchaos.e2e.random-runs`) of 1 to 3 kills in a row, the later ones counted from the restart, so
                   they also fall in the recovery pass. After each kill: `world.restart()` (same SQLite file, mirror and
                   fake GitHub), recovery pass, loop to the end.
Asserts:           (1) no issue title, issue or PR marker, PR head, comment dedupe key, review commit, merged PR or
                   tag twice, one release report, one release branch; (2) the state equals the state of the uninterrupted
                   run: candidate, jobs by kind, release record, issues (labels, open), PRs, reviews, comments by dedupe
                   key, branches, tags, merges, deleted branches, with commit ids replaced by names.

WP6.4 decisions and deviations (for the owner to review):
1. **The kill is simulated in process** (no JVM SIGKILL): a SimulatedCrash at a gateway call, which leaves the SQLite file
   and the fake GitHub as the call boundary left them. A real SIGKILL also lands between two SQLite transactions and inside
   git commands; the daemon's store writes between two gateway calls are covered, a kill in the middle of a transaction (SQLite
   rolls it back) or of a mirror git command is not. The supervisor lifecycle points stay with `SupervisorRecoveryTest` and
   `GracefulShutdownTest`; the agent jobs here are completed by the test, not by FakePodman.
2. **`CrashingGateway` is more faithful than `RecordingGitHubGateway`** where the restarted daemon depends on it: it
   follows the intent-first protocol (`intent` event before the call, `intent_done` after it; the recovery rows 13 to 15
   read the `push_tag` intent), a merged PR stays merged and a second merge returns the first merge commit, a push to a head
   branch moves the head of its PR, and a tag names its commit. The base fake is unchanged.
3. **Two daemon gaps found by the test and fixed** (all would have left a run different from the uninterrupted one):
   - A kill between the `merged` status and the closing of the issue or the deletion of the branch left a final `MERGED`
     candidate with an open issue and a branch on origin: the reconciler skipped terminal candidates. `recordMerged` now
     calls `finishMerged` (close the issue, delete the branch; idempotent) and the reconciler calls it for a `MERGED`
     candidate whose issue is open or whose branch is on origin (row 7, counted as `MERGE_RECORDED`).
   - `ReleaseOrchestrator.finishTagged` saved the `TAGGED` record before it opened the release report, so a kill between
     the two never opened it. The issue comes first now; a kill in between leaves the release `verifying` with its tag on
     origin and the next pass finishes it (rows 13 to 15). `performFailure` has the same order for the same reason (alert and
     failure issue, then the `verification_failed` record).
4. Not covered, as before: the version-bump branch (WP5.5 flow; the test repository has no version file, so the bump service
   does nothing), `MERGING` (the train never sets it), CI retrigger and `stale branch` requeues (one candidate, the CI of the
   test passes).
```

### 5.16 Phase 7 handoff (WP7.1 to WP7.4: Real agent assets), 2026-12-04

**Commit(s):** none (the files are uncommitted). Later WPs of the phase append their handoff blocks below.

```
WP 7.1 handoff (Dockerfile.agent, build wrapper)
Commit(s):         none yet
Files:             created: jchaos/docker/Dockerfile.agent, jchaos/docker/SHA256SUMS (tracked, no checksum lines yet),
                    jchaos/scripts/build-agent-image.sh (0755), jchaos/.dockerignore
                  changed: .gitignore (three operator files; `/jchaos/bobshell/` was already there),
                    jchaos/docs/architecture/agent-containers.md (new 7.2.3, one sentence of 7.2.2),
                    jchaos/docs/plan.md (Base Image item: finding; Bob Shell install item: closed except the symlink question;
                    version label item and its checklist line: done)
                  not touched: anything under jchaos/daemon/ (grep: only the stub build mentions a Dockerfile)
Provides:          scripts/build-agent-image.sh [--check]: checks the inputs, reads the Bob version, builds and tags
                    jchaos-agent:<bob-version>-<YYYYMMDD>.<n>; the part after the colon is `image.tag`.
                    The image: UBI 10 minimal at a pinned digest, UID 1001, JAVA_HOME=/opt/bootjdk, JT_HOME=/opt/jtreg,
                    bob on PATH, /opt/jchaos/{skills,scripts,prompts}, label jchaos.bob-version, entrypoint as the stub.
Tests:             bash -n on the three scripts, shellcheck on the wrapper: clean.
                    Wrapper run with the real inputs missing: 4 problems listed, exit 1 (three files, registry login).
                    Wrapper failure paths on a trial copy: bad checksum, missing bobshell, two installs, broken install: each
                    reported, exit 1; no node on the host: falls back to package.json; all good: exit 0 with the tag.
                    Trial build (details in agent-containers.md 7.2.3): built, bob --version 2.1.0, label 2.1.0, UID 1001
                    with --read-only and tmpfs, tools present, `release` kind started release.sh, `author` kind reached bob.
                    Dockerfile failure paths (missing file, wrong checksum, no SHA256SUMS line, empty or missing bobshell,
                    no BOB_VERSION): each stops stage 1 with a message. Stub image still builds with the new .dockerignore.
                    cd jchaos/daemon && ./mvnw -B -ntp verify: BUILD SUCCESS, 1055 tests, 0 failures (unchanged).
Deviations:        (1) ccache arrives as an operator file, not a package (decision 4). (2) The build is the wrapper, not a
                    bare `podman build` (13.2 says the latter; decision 2). (3) The Dockerfile cannot be built from the public
                    UBI repositories: six -devel packages are missing there (decision 5).
Change requests:   none for the daemon. If the owner picks option (b) or (c) of decision 5, Dockerfile.agent and the skills'
                    `configure` line change.
Open questions:    decision 5 (the six -devel packages), decision 4 (ccache source), and the digest on registry.access.redhat.com.
Follow-ups:        WP7.4: perl, procps-ng, patch if a build or test needs them; GCC 14 against the 11.0.x tree; pids limit,
                    image scan (Trivy on the image), timing of the real build.
```

**Decisions and deviations for the owner to review (WP7.1):**

1. **Base image and digest.** `registry.access.redhat.com/ubi10/ubi-minimal@sha256:aebb7daf...4332` (index of `latest`, 2026-12-04, no login required). UBI 10 because UBI 9 has Node 16 as the default `nodejs`; the stub is UBI 10 too. `microdnf upgrade` runs in the build, so patches after the digest are included (the image is not bit-reproducible from the digest alone).
2. **Wrapper instead of a bare `podman build`.** `COPY` cannot give a readable message, so `scripts/build-agent-image.sh` does the checks, reads the version and passes it as `BOB_VERSION`. A bare `podman build` fails at the first step with a message that names the wrapper. 13.2 and 7.1 still show the bare command: the docs were not changed beyond the 7.2.3 note.
3. **Operator input names and checksums.** `docker/boot-jdk.tar.gz`, `docker/jtreg.zip`, `docker/ccache.tar.xz`, pinned by lines in the tracked `docker/SHA256SUMS`. The Bob Shell is accepted at `bobshell/bin/bob` or at exactly one `bobshell/<name>/bin/bob` (the existing `bobshell/bob-2.1.0/`). The Dockerfile's first stage verifies, unpacks and checks the content (JDK reports 11, jtreg has `bin/jtreg` and `lib/jtreg.jar`, ccache runs).
4. **ccache from a tarball.** No UBI or RHEL repository carries it (EPEL does). The static release of the ccache project is pinned like the Boot JDK. Alternative: EPEL 10 in the build (third-party repository, floating version). Decide.
5. **Six `-devel` packages are missing from the UBI 10 repositories** (also UBI 9): `libXrandr-devel libXtst-devel libXt-devel libXi-devel cups-devel alsa-lib-devel`. Both `registry.access.redhat.com` and `registry.redhat.io` serve the same UBI repositories, so a login does not help. `Dockerfile.agent` assumes option (a), a build on a RHEL host with a subscription (entitlements are mounted by Podman); it fails at `microdnf install` otherwise. **This machine is not such a host**, so unless the owner chooses (b) an approved extra repository such as CentOS Stream 10 AppStream and CRB, or (c) `--disable-headful` with fewer packages (changes the skills), the real image cannot be built here. Option (a) was not tested.
6. **Package list** is in agent-containers.md 7.2.3. `JAVA_HOME=/opt/bootjdk` is set so that the bare `bash ./configure` of `release.sh` finds the Boot JDK; `JT_HOME=/opt/jtreg` is where `configure` looks for jtreg. `bootjdk/bin` is not on `PATH`.
7. **Added `jchaos/.dockerignore`** (excludes `daemon/`, `docs/`, the wrapper): the context was the whole `jchaos/` tree including `daemon/target/`. The stub build is unaffected (same image id).
8. **Trial limits.** The trial used the public UBI 10 image, dummy Boot JDK, jtreg and ccache archives and a Dockerfile copy without the six packages, so the committed `Dockerfile.agent` itself has not been built. The Bob Shell was the real 2.1.0 install, which ran under the image's Node 22.23.5. Trial images and temporary files were removed; `jchaos-agent:stub` is kept.

**Operator inputs still needed to finish the real build (WP7.1):**

1. **`jchaos/docker/boot-jdk.tar.gz`**: a Linux x64 JDK 11 tarball with one top-level directory (for example a Temurin 11 build from adoptium.net, or a Red Hat OpenJDK 11 build). Its checksum from the publisher goes into `jchaos/docker/SHA256SUMS` as `<sha256>  boot-jdk.tar.gz`.
2. **`jchaos/docker/jtreg.zip`**: the jtreg release that `make/conf/jib-profiles.js` of the target tree names (`jtreg-7.3.1+1.zip` on `master` on 2026-12-04), from the OpenJDK jtreg builds. Line `<sha256>  jtreg.zip`.
3. **`jchaos/docker/ccache.tar.xz`**: the static `ccache-<version>-linux-x86_64.tar.xz` of the latest stable ccache 4.x from github.com/ccache/ccache/releases (or a decision to use EPEL instead, decision 4). Line `<sha256>  ccache.tar.xz`.
4. **`jchaos/bobshell/`**: already present locally as `bobshell/bob-2.1.0/`; keep exactly one install there.
5. **No login required** for `registry.access.redhat.com` (the default). To use `registry.redhat.io` instead: `podman login registry.redhat.io` and pass `BASE_IMAGE=registry.redhat.io/ubi10/ubi-minimal@sha256:<digest>` to `build-agent-image.sh`.
6. **The owner's decision on decision 5**, and a build host that satisfies it.
7. Then run `jchaos/scripts/build-agent-image.sh`, put the printed tag into `image.tag` in `jchaos.properties`, and run `jchaosctl doctor` (the image check and the egress check use the image).

```
WP 7.2 handoff (egress proxy, systemd units, runbook)
Commit(s):         none yet
Files:             created: jchaos/proxy/{jchaos_proxy.py (0755), test_jchaos_proxy.py, Containerfile, allowed-hosts.txt},
                    jchaos/systemd/{jchaosd.service, jchaos-proxy.service}, jchaos/docs/runbook.md
                   changed: jchaos/docs/architecture/agent-containers.md (new 7.2.4 only), jchaos/docs/plan.md (section 1,
                    Egress Proxy item), jchaos/PROGRESS.md
                   not touched: anything under jchaos/daemon/ (EgressProxyCheck and CliPodmanClient.checkEgress are right)
Provides:          the reference proxy (CONNECT-only allowlist, port 443, no TLS interception, global addresses only), run as
                    a rootless container on `jchaos-agents` (--internal, fixed subnet 10.89.77.0/24, address 10.89.77.2) and
                    `jchaos-egress`; user units jchaosd.service and jchaos-proxy.service; the runbook (prerequisites, files,
                    network and proxy, start, doctor, changing the allowlist, stop).
Tests:             proxy: `python3 -m unittest` in jchaos/proxy, 14 tests, OK on the host (Python 3.14) and in ubi10 (3.12).
                    Real rootless Podman 5.8.9, stub image, real hosts: allowed hosts exit 0, example.org exits 56, no route
                    out of the internal network, DNS of the proxy name works, nothing listens on the host, a wildcard-only
                    list works. `jchaosctl doctor`: egress proxy PASS; FAIL for proxy stopped, bad proxy.url, missing network,
                    non-internal network, allowed host not on the proxy list, example.org on the proxy list. Startup check:
                    the real unit with dummy keys and the proxy stopped refuses to start (exit 1), restarts every 10 s and
                    fails after 5 restarts (StartLimit); it never reached GitHub. `systemd-analyze --user verify`: clean for
                    both units. `systemctl --user show`: the unit values of 10.2. Details: agent-containers.md 7.2.4.
                    cd jchaos/daemon && ./mvnw -B -ntp verify: BUILD SUCCESS, 1055 tests, 0 failures (unchanged; only the
                    accepted "no defined module name" WARN).
Deviations:        (1) A fixed subnet and `--ip` for the proxy (decision 2). (2) Own proxy script instead of Squid or tinyproxy,
                    which UBI lacks (decision 3). (3) jchaosd.service uses %h for JCHAOS_HOME and the jar, and adds
                    jchaos-proxy.service to Wants= and After= (decision 6). (4) The proxy has its own allowlist file besides
                    jchaos.proxy.allowed-hosts (decision 4).
Change requests:   none for the daemon or the pom.
Open questions:    none blocking. Decisions 2 to 6 are for the owner to review.
Follow-ups:        WP7.3: the egress check with the real agent image, the hosts and telemetry of the real Bob client through
                    the proxy, whether release.sh needs no network. Root-only steps (linger, boot start) and a full daemon
                    run through the unit (SuccessExitStatus=143 on a stop). Scan the proxy image (Trivy) like the agent image.
```

**Decisions and deviations for the owner to review (WP7.2):**

1. **Answer to "how does an internal rootless network reach the proxy": a dual-homed proxy container** (`--network jchaos-agents:ip=10.89.77.2 --network jchaos-egress`), as the architecture already says. Verified (agent-containers.md 7.2.4): agent containers on `jchaos-agents` have no route out and resolve `jchaos-proxy`; nothing is published or bound on the host. The host-side option (b) was not tried.
2. **Fixed subnet and address.** To make the proxy listen only on its internal address, `jchaos-agents` is created with `--subnet 10.89.77.0/24` and the proxy gets `--ip 10.89.77.2` and `--listen 10.89.77.2:3128`. The subnet is the operator's to change if it collides.
3. **Proxy software: `jchaos/proxy/jchaos_proxy.py` (about 230 lines, Python standard library) on UBI 10 minimal.** Squid and tinyproxy are not in the UBI 10 repositories, and HAProxy and nginx need a larger configuration to be a CONNECT allowlist proxy. The script is custom code on a security boundary, so it is small, has 14 tests, refuses non-global addresses (so an allowed name cannot reach the host) and logs only host names. A reviewer may prefer a Squid image from a third-party source; the check and the units do not change if the container name and port stay.
4. **Two allowlists.** The proxy reads `~/.config/jchaos/allowed-hosts.txt`, the daemon reads `jchaos.proxy.allowed-hosts`; the runbook says to keep them equal. The reference file has the five default hosts including `bugs.openjdk.org` (the work order listed four; 10.1 lists five).
5. **Image base digest.** `Containerfile` uses the same `registry.access.redhat.com/ubi10/ubi-minimal@sha256:aebb7daf...` as WP7.1 (no login required). The image runs `microdnf upgrade`, so it is not bit-reproducible from the digest.
6. **`jchaosd.service`.** As specified in 10.2, except `Environment=JCHAOS_HOME=%h` and `%h/app/quarkus-run.jar` instead of `/var/jchaos` (identical when the account's home is `/var/jchaos`), and `jchaos-proxy.service` in `Wants=` and `After=`. `network-online.target` and `time-sync.target` are kept as specified; a user manager does not provide them, so they have no effect. `jchaos-proxy.service` is `Type=exec` (`podman run` in the foreground), `Restart=on-failure`, `RestartSec=10s`, with the same start limit.
7. **Leftover objects of other tasks:** two networks `jchaos-e2e-1801935` and `jchaos-e2e-422935` existed before this work and were left alone. Everything this work created (units, networks, images, containers, the throwaway home, the test env file) was removed; `localhost/jchaos-agent:stub` is kept.

**Operator inputs still needed (WP7.2):**

1. A host (or the same one) with the service account, subuid/subgid, `loginctl enable-linger jchaos` (root), then the runbook sections 1 to 4. Not run here: the root steps and a reboot.
2. The two keys in `~/.config/jchaos/jchaos.env` (mode 0600) and `jchaos.properties` with the real `image.tag`.
3. The real agent image (WP7.1 inputs) and then `jchaosctl doctor`: the egress check must pass with the real image (it needs `curl`, which the Dockerfile installs).
4. A real stage run through the proxy (WP7.3): the hosts Bob really needs (trim `allowed-hosts.txt` and `jchaos.proxy.allowed-hosts` together), telemetry, MCP and the update check, and a run of the full daemon under the unit (`SuccessExitStatus=143`).
5. No registry login needed for `proxy/Containerfile` (uses `registry.access.redhat.com` by default). To switch to `registry.redhat.io`: `podman login registry.redhat.io` and `--build-arg BASE_IMAGE=registry.redhat.io/ubi10/ubi-minimal@sha256:<digest>`.

```
WP 7.3 handoff (Real Bob signatures, proxy validation, skill loading), 2026-12-09
Commit(s):         none yet
Files:             changed: jchaos/docker/Dockerfile.agent (Fedora minimal base, all -devel packages),
                    jchaos/docker/SHA256SUMS (pinned boot-jdk, jtreg, ccache), jchaos/docs/plan.md, jchaos/PROGRESS.md
Provides:          real image jchaos-agent:2.1.0-20261209.1 built with Bob Shell 2.1.0; jchaosctl doctor egress proxy check PASS
                    with the real image; verified CONNECT proxy routing to api.us-east.bob.ibm.com:443; confirmed error signatures:
                    invalid key gives stderr "Error: Request Failed. Invalid or expired API key." (BOB_UNAVAILABLE, exit 1),
                    turn/cost limit gives stream error "The task reached the maximum of N turns." followed by result event (LIMIT_REACHED, exit 0);
                    confirmed skill loading from ~/.bob/skills symlink via use_skill tool.
Tests:             build-agent-image.sh --check and full build: exit 0, image built & tagged jchaos-agent:2.1.0-20261209.1.
                    jchaosctl doctor: egress proxy PASS (4 allowed hosts reachable, 1 wildcard skipped, example.org refused).
                    Live test container on jchaos-agents network with real BOB_API_KEY: successfully authenticated to Bob, loaded
                    jchaos-job-contract skill, streamed message/tool_use/tool_result/error/result events to /job/bob.jsonl, exit 0.
                    cd jchaos/daemon && ./mvnw -B -ntp test: BUILD SUCCESS, 1055 tests, 0 failures.
Deviations:        Switched Dockerfile.agent base from UBI 10 minimal to Fedora minimal (registry.fedoraproject.org/fedora-minimal)
                    to provide full OpenJDK build -devel dependencies (libXrandr-devel, libXtst-devel, libXt-devel, libXi-devel, cups-devel, alsa-lib-devel).
Change requests:   none for the daemon.
Open questions:    none blocking.
Follow-ups:        WP7.4: skill validation by running each job kind against real openjdk commit fixtures.
```


```
WP 7.4 handoff (Skill validation on real openjdk/jdk commits), 2026-12-10
Commit(s):         none yet
Files:             changed: jchaos/docker/Dockerfile.agent (one line: `chmod -R u=rwX,go=rX /out/jtreg`),
                    jchaos/docs/architecture/agent-containers.md (7.2.3), jchaos/docs/plan.md, jchaos/PROGRESS.md
                   not changed: skills, prompts, entrypoint, release.sh, daemon (no skill or prompt needed a fix, see below)
Provides:          every job kind run by hand in the real image, as the daemon would (same `podman run` arguments as
                    CliPodmanClient, `/workspace/{jdk,job,ccache}` mounts, reference clone on a mirror, real Bob, real JBS through
                    the proxy). 10 agent runs on the final image (and 5 earlier ones on `...20261209.1`) and 3 release
                    runs; every `result.json` of the final image is valid against `result.schema.json`
                    (Draft 2020-12 `jsonschema`), all `job.json` valid against `job.schema.json`, no secret in any job file,
                    `container-stderr.log` empty in every run, worktrees clean after every run.
                   New image `jchaos-agent:2.1.0-20261210.1` (the jtreg fix; builds on the owner's `/workspace` layout, `...-20261209.2`).
Tests:             Image used: `localhost/jchaos-agent:2.1.0-20261210.1` (triage `t1`-`t4` and the old author run on `...20261209.1`
                    are kept as evidence of findings 1 and 2). Fixtures: mirror = local `jdk11u` clone plus `openjdk/jdk` master
                    fetched as `refs/remotes/upstream-jdk/master`; base `master` tip `bfe9211d8a9` (11.0.33, 2026-10-20).
                    | kind | fixture | outcome | check | cost (Bobcoins) | time |
                    | triage t1 | JDK-8392785 (e01ef3a, JDP bounds check) | ACCEPT, security true | valid | 0.31 | 24 s |
                    | triage t2 | JDK-8272746 (848b16a, already in tree as bfe9211d8a9) | EXCLUDE, found the existing backport | valid | 0.26 | 18 s |
                    | triage t3 | JDK-8389730 (2e08ef3, Valhalla only) | EXCLUDE, function absent in 11 | valid | 0.25 | 17 s |
                    | triage t4 | JDK-8385076 (c6aaf91, security follow-on; JBS anonymous access denied) | EXCLUDE, already in tree (37493ef5e7d) | valid | 0.37 | 28 s |
                    | author a1 | JDK-8392785 | READY, 1 commit, `Backport of`/`JBS:`/`Assisted-by` trailers, copyright conflict resolved, build pass | valid, bundle verifies against base_sha, head_sha = bundle HEAD | 1.34 | 30 min |
                    | author a2 | JDK-8389730 | CANNOT_BACKPORT, no commit, no bundle | valid | 0.31 | 23 s |
                    | review r1 | a1's head | REQUEST_CHANGES: diff faithful, build pass, test target fails (multicast, finding 3) | valid | 1.99 | 27 min |
                    | review r2 | hand-made flawed head (touches `.github/`, `len < 0`, all-zero `Backport of`) | REQUEST_CHANGES, all 3 planted defects found with correct severity | valid | 0.28 | 20 s |
                    | fix f1 | r2 head + `review-1.md` | READY, 1 new commit (reverts `.github/`, restores `len < 1`), build pass, bundle, new head_sha | valid | 1.10 | 8 min |
                    | fix f2 | a1 head + `ci-failure.log` (G1 timeout on a 2-core runner) | CI_UNRELATED, no code change | valid | 0.33 | 24 s |
                    | release | master tip, 11.0.33 / 2026-10-20 | PASS, exit 0, `java -version` first line `openjdk version "11.0.33-internal" 2026-10-20` | `release.log` first line `RESULT: PASS` | none | 463 s (12 CPUs, `--network none`) |
                    | release | same tree, 11.0.34 / 2027-01-19 | `RESULT: FAIL VERSION_MISMATCH`, exit 1 | first line as specified | none | 1 s |
                    Measurements (12 CPUs, 9 GB, no Bob): full `configure` + `make images` with an empty ccache 522 s, with a warm
                    ccache 174 s (1832 of 1832 compiler calls hit; cache 0.6 GiB of the default 5 GiB). `pids.peak` of the cgroup:
                    264 (cold build), 316 (warm build), 441 (jtreg run, `HashMap` and `sun/management/jdp`), against `limits.pids`
                    4096. All jobs build at `/workspace/jdk`, so they can share one ccache; the warm run above hit it fully.
                    Triage checkout (`git checkout` over the mirror's alternates): 617 MB apparent, 760 MB on disk, `.git` 9.5 MB,
                    73 s (measured while a 12-CPU build ran). Mirror with `jdk11u` and `jdk` master: 910 MB. A triage run needs
                    no build and takes 17 to 28 s and 0.25 to 0.37 Bobcoins; the author and review runs 1.3 to 2.0 Bobcoins
                    (23 to 30 min with jtreg), so `bob.max-cost.*` defaults leave a wide margin for these small changes.
                    GCC 16.2.1 (Fedora minimal) builds the 11.0.33 tree without errors, which closes the WP7.1 follow-up on GCC 14.
                    perl, procps-ng and patch were not needed by build, jtreg or the agent.
                    cd jchaos/daemon && ./mvnw -B -ntp verify: not rerun, no Java or test code changed (the Dockerfile has no
                    unit test; `build-agent-image.sh` ran clean).
Findings:          1. FIXED. `/opt/jtreg` was unreadable for UID 1001: `unzip` kept directory modes `0700 root` from the archive, so
                       every `make run-test` failed with "jtreg framework is not found" and the agent had to report `skipped`.
                       `Dockerfile.agent` now runs `chmod -R u=rwX,go=rX /out/jtreg` in stage 1; new tag `...-20261210.1`.
                    2. FIXED by the owner's `/workspace` layout. With `/job` outside Bob's workspace, Bob cancelled `read_file` on
                       `/job/job.json` ("Tools are blocked from working outside of the current workspace. Do not attempt to work
                       around this by using execute_command"). Of the four old triage runs, two tried `read_file` and were blocked:
                       one then used `cat`, the other (JDK-8272746) obeyed the message, wrote no `result.json` and ended with exit 0
                       (a failed attempt); the other two used `cat` from the start. After the move, no run of the final image had a
                       tool call blocked for being outside the workspace, and all 4 triage runs read the job with `read_file`.
                    3. OPEN, owner decision. Tests that need multicast cannot run in the agent container
                       (`java.net.SocketException: No such device` at `MulticastSocket.joinGroup`, the same with
                       `-Djava.net.preferIPv4Stack=true`). `test/jdk/sun/management/jdp` is such a group. Author and fix reported
                       `tests.status: skipped` with the reason and an ad hoc check of the changed code; the reviewer, correctly by its
                       skill, returned `REQUEST_CHANGES` on a faithful backport because its required target fails. In production
                       this becomes a review and fix loop until the attempts are used. Options: (a) accept `skipped` when the
                       same target fails the same way on `base_sha` (the skills would say so and the reviewer would compare); (b)
                       give the agent containers a multicast-capable network (not tried); (c) let the author pick targets that
                       run in the sandbox. Nothing changed.
                    4. OPEN, owner decision. A commit-message finding cannot be fixed by a `fix` job (no history rewrite), yet the
                       reviewer rated a wrong `Backport of` sha `major`. The daemon builds the squash message itself
                       (`pull-request-lifecycle.md`, merge gate), so the commit messages on the branch never reach `master`. The reviewer skill
                       could rate message findings `minor`. The `fix` agent handled it correctly: it fixed findings 1 and 2, left
                       finding 3 and said why in `adaptations`. Nothing changed.
                    5. OBSERVATION. The reviewer skipped the build and tests when it had already found blockers, set
                       `tests.status: skipped`, `tests.targets: []` although `test_targets` was non-empty, and `tests.log:
                       "jtreg.log"` for a file that does not exist. The result is schema-valid and the verdict is right and
                       cheap (20 s), so it is arguably desirable, but the skill says to run the targets. The owner may want
                       the skill to say that early exit is allowed for `REQUEST_CHANGES` and `REJECT`.
                    6. OBSERVATION. For a `fix` job the entrypoint also creates `result.bundle` for `CI_UNRELATED` (the range
                       `base_sha..HEAD` contains the PR's existing commits). The supervisor harvests a bundle only for `READY`,
                       so it is ignored. Harmless.
                    7. OBSERVATION. A `fix` job has no `test_targets` in `job.json` (only `review` has), so the fix agent chose
                       targets itself from the directory of the change. It chose sensibly; the schema could add the field.
                    8. OBSERVATION. Security bugs (JDK-8385076) are not readable anonymously in JBS; triage handled it by comparing
                       the diff with `master` history, which found the existing backport. Fine as is.
Deviations:        none from the contract. The owner's `/workspace` layout and the Dockerfile fix are the only repository changes.
Change requests:   none for the daemon. Findings 3 to 5 may change `backport-author`, `backport-reviewer` and `fix-mode.md` after the
                    owner decides (each change needs an image rebuild and a new tag).
Open questions:    findings 3 and 4 (owner decisions); the version format check (`plan.md` section 4) is confirmed on this
                    tree (`11.0.33-internal`), to be checked once more on the real seeded tree in phase 8.
Follow-ups:        Phase 8. Reproducing the runs: the harness is not tracked. It lives in `/.cache/wp74/` (git-ignored): a
                    `jobctl.sh` that creates a reference clone (`git init`, `objects/info/alternates` pointing at the mirror's
                    `objects`, `git checkout --detach <sha>`), writes `job.json`, and runs `podman run` with the arguments of
                    `CliPodmanClient` (`--userns=keep-id:uid=1001,gid=1001 --read-only --tmpfs /tmp --tmpfs /home/agent
                    --cap-drop=ALL --security-opt=no-new-privileges --cpus <build_jobs> --memory 9g --pids-limit 4096`, mounts
                    `worktree:/workspace/jdk`, `mirror.git/objects` read-only at its host path, `jobdir:/workspace/job`,
                    `ccache:/workspace/ccache` for author/review/fix, network `jchaos-agents` with `HTTPS_PROXY`, or none for release).
                    Delete `/.cache/wp74/` (several GB of worktrees, builds and job logs) when it is no longer needed.
```


**Decisions and deviations for the owner to review (WP7.4):**

1. **Multicast tests cannot pass in the container** (finding 3). This decides whether a faithful backport that touches a
   multicast-dependent area can ever be approved.
2. **Commit-message findings the `fix` job cannot repair** (finding 4).
3. **Early exit of the reviewer** (finding 5): accept it in the skill text, or require the build and tests.
4. **Image tag.** The current image is `jchaos-agent:2.1.0-20261210.1`; set `image.tag=2.1.0-20261210.1` in `jchaos.properties`.



---

## 6. Gotchas learned (save yourself the time)

* Plain `SmallRyeConfigBuilder` in unit tests needs
  `.withConverter(Duration.class, 100, new io.quarkus.runtime.configuration.DurationConverter())`; then `5m`, `3d`
  and `3h` bind.
* Static helper methods on a `@ConfigMapping` interface work.
* The production jar needs `JCHAOS_HOME` (a directory with a `jchaos.properties` that sets at least
  `jchaos.image.tag`) and, for the daemon, both keys in the environment. Try it with a throwaway home:
  `JCHAOS_HOME=$(mktemp -d); echo jchaos.image.tag=x > $JCHAOS_HOME/jchaos.properties; GITHUB_API_KEY=... BOB_API_KEY=...
  java -Duser.timezone=UTC -jar target/quarkus-app/quarkus-run.jar` (no subcommand = daemon; the flag is required, the daemon
  refuses to start in any other JVM time zone), or with `status` / `doctor` (no keys needed). `./mvnw quarkus:dev` passes
  the flag itself (the `jvmArgs` of the quarkus-maven-plugin in the pom).
  A shell command that starts the daemon in the background ends it when the command ends: start and stop it inside one
  command (`... & PID=$!; sleep 6; kill -TERM $PID; wait $PID`).
* `quarkus-picocli` needs one `@TopCommand` (`JchaosCommand`); `@QuarkusMainTest` + `QuarkusMainLauncher` runs the real
  entry point in tests (`JchaosctlTest`).
* `${JCHAOS_HOME}` in a `%prod` property that Quarkus reads while packaging fails the `verify` build
  (`SRCFG00011`): give such a property a default (`${JCHAOS_HOME:/var/jchaos}`).
* A `LoggingFilter` must not replace only the message of an `ExtLogRecord`: `setMessage(String)` resets the format
  style and `%s` placeholders reach the log unexpanded. Format first, then `setMessage(text, FormatStyle.NO_FORMAT)`.
  `ExtLogRecord.getFormattedMessage()` is deprecated (`-Werror`): use `ExtFormatter.formatMessage`.
* `-Xlint:try` fails the build on a try-with-resources variable that is never used: close the resource by hand.
* AssertJ `assertThat(store.write(d, w -> ...))` is ambiguous (Predicate overloads): use a typed helper method.
* `ResultSet.wasNull()` must be called right after the column read.
* Flyway 13 with SQLite needs only `flyway-core`; `Flyway.configure().dataSource("jdbc:sqlite:...")`.
* json-schema-validator 3.0.9: `SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)`, and the schema
  `$id` must be an absolute IRI (see the WP1.5 deviation).
* A `ProcessBuilder` resolves a bare command through the parent's `PATH`; `DefaultProcessRunner` does it itself.
* `application.properties` profiles: `%prod.quarkus.config.locations=${JCHAOS_HOME}/jchaos.properties`,
  `%prod.jchaos.home=${JCHAOS_HOME}`. `%test` and `%dev` use `target/jchaos-home` and fixed `image.tag` values.
* `EventCatalogueTest` reads the DDL from `data-formats.md`, so a code change that gets ahead of the docs fails the
  test. Change the doc first, then the code.
* The file tool refuses to write a `.gitignore` (it matches its own ignore patterns); use the shell for it.
* Sandboxed shell commands failed once (`ripgrep not found`); plain commands without the sandbox flag work.
* **External edits.** After the design gate, six files were modified outside the agent's session:
  `store/ColumnPatch.java`, `config/JchaosConfig.java`, `config/JchaosConfigValidator.java`,
  `src/main/resources/application.properties`, `config/JchaosConfigTest.java` and `ApplicationBootTest.java`. They were
  reviewed on 2026-11-23 (section 5.3): no contract moved.

## 7. Open questions for the owner

1. ~~Are the contracts accepted for phase 2 and later?~~ Answered: the gate was closed on 2026-11-23.
2. ~~Continue with phase 2, or stop?~~ Answered 2026-11-27: continue; the owner starts phase 2 in a new task.
3. Real Bob endpoint hostnames and whether the Bob Shell honours `HTTPS_PROXY` (both open in `plan.md`). **Narrowed
   2026-12-02 (D9):** the hostnames are now those of IBM's firewall documentation (`*.us-east.bob.ibm.com`,
   `api.us-east.bob.ibm.com`, `login.ibm.com`, `myibm.ibm.com`, port 443) and are the default `proxy.allowed-hosts`; the
   2.1.0 source sets the undici global dispatcher from `HTTPS_PROXY`, `https_proxy`, `HTTP_PROXY`, `http_proxy` and
   `ALL_PROXY` at startup, so `fetch` traffic is proxied. **Still open (WP7.2/WP7.3, a real run through the real proxy):**
   whether the Bob proxy documentation page (empty in retrieval) adds hosts or a CA setting, and whether the telemetry
   (gRPC), MCP and update-check traffic honour the proxy or only fail quietly. The doctor check does not probe wildcards.
   Tracked as the WP7.3 real-run checklist in `plan.md` (owner decision, 2026-12-03).
4. ~~`StateReader` has no lookup "was command id X applied?" (14.4 requires idempotent command application).~~
   **Resolved 2026-12-02 (D5, owner decisions): reading A.** `boolean StateReader.commandApplied(String commandId)` was
   added (contract change, approved): `SELECT 1 FROM events WHERE type = 'command_applied' AND
   json_extract(detail_json, '$.id') = ?` in `SqlReader`, so `SqliteStateStore`, the writer and `ReadOnlyState` all have
   it. No schema change (no index, table, event type or sync key: the `command_applied` events are one per operator
   command, so the scan over `events_type` is small). Only `command_applied` ids count; a `command_rejected` id does not,
   and a crash between a `command_rejected` event and the file move may write a second `command_rejected` for the same
   `id`, which is accepted. Docs: `data-formats.md` 14.4 (the lookup, the crash replay, the rejected rule, the ULID rule).
   Code: `StateReader`, `SqlReader`; tests: `SqliteStateStoreTest.commandAppliedIsTrueOnlyForAnAppliedCommandId`.
   No other implementer or fake of `StateReader` exists (`IntentTest` uses a `Proxy`). The consumer that reads the
   `commands/` files and calls it was written in WP3.3 (`ops/CommandConsumer`, section 5.10).
5. ~~`jchaosctl doctor` needs GitHub token scopes and clock skew (10.2, 13.8 step 1) and no operation provides them
   (`X-OAuth-Scopes` and `Date` headers).~~ **Resolved 2026-12-02 (D4): left for WP3.1.** The `token scopes` and
   `clock skew` `DoctorCheck` beans, their startup run and the clock gate are delivered with the REST client; the docs
   (10.2, 3.4, `implementation.md` WP3.1 row) now say so. No contract change. Until then `doctor` does not check them,
   so 13.8 step 1 cannot pass fully before WP3.1.
6. ~~Should work be committed?~~ Answered: the owner committed phase 1 on branch `jchaos` (see the header). Any
   commit made by an agent needs the footer `Assisted-by: IBM Bob <version>`.
7. ~~The systemd unit must tolerate exit status 143 (SIGTERM ends the JVM with 143): `SuccessExitStatus=143`. The docs of
   10.2 and 13.8 do not mention it (WP1.6 handoff, open question a).~~ **Resolved 2026-12-02 (D7, owner decision).**
   The architecture and implementation docs (`configuration-and-operations.md` 10.2, `daemon-design.md` 3.1, and
   `implementation.md` WP7.2 & 13.8) are updated with the full systemd user unit specification: `SuccessExitStatus=143`,
   `Restart=on-failure`, `RestartSec=10s`, `StartLimitIntervalSec=300s`, `StartLimitBurst=5`, `UMask=0077`,
   `TimeoutStopSec=660s`, `LimitNOFILE=65536`, `NoNewPrivileges=yes`, `EnvironmentFile=%h/.config/jchaos/jchaos.env`,
   and user linger requirements. Creation of the physical unit file (`jchaos/systemd/jchaosd.service`) is assigned to WP7.2.
   **Done (WP7.2, 2026-12-04, 5.16):** the unit exists and `systemd-analyze --user verify` is clean.
8. ~~`java -version` comparison of `release.sh` (plan.md "Version Check Format"): see the WP5.4 handoff. The Bob side of
   the version question (D9, 2026-12-02): `bob --version` prints `2.1.0` and, on a second line, `commit: 8afc0007b`; the
   image label `jchaos.bob-version` should hold the first line (`plan.md` "Version label"); `ImageCheck` only requires a
   non-blank label and parses nothing, so no code depends on the format. The Dockerfile sets it in phase 7.~~
   **Resolved 2026-12-03 (owner decision): fix the format now, in the docs only.** `release.sh` (unchanged) compares the
   quoted version on the FIRST line of `java -version`, with the suffix from the first `-` or `+` dropped, exactly with
   `RELEASE_VERSION`; date, vendor and the `java.version` property are not compared (failure `JAVA_VERSION_MISMATCH`).
   The Bob label `jchaos.bob-version` is the first line of `bob --version` (`2.1.0`, not the `commit:` line);
   `ImageCheck` stays "non-blank". Written into `implementation.md` 13.3.3, `jobs-and-scheduling.md` (release job),
   `agent-containers.md` 7.1 and `plan.md` (sections 2 and 4). Still open: confirm against the real seeded tree
   (phase 7/8) and set the label in the real Dockerfile (phase 7).
9. Phase 2 decisions for review: the 15 items of 5.8. The ones most likely to need a change: ~~4 (skills baked into the
   image rather than mounted)~~ (**resolved 2026-12-02: the owner kept them baked in**), ~~8 (3 free retries per job, no
   alert yet)~~ (**resolved 2026-12-02: alert issue opening deferred to Phase 4 alerting subsystem; per-job free retry cap removed entirely**), and ~~9 (job directory kept after success)~~ (**resolved 2026-12-02: kept for the new `retention.job-logs`, 14d, swept by the supervisor; retries still delete earlier logs; the disk guard may prune early (WP6.3)**).
10. The real `bob.jsonl` event shapes and error signatures are known only from the Bob Shell 2.1.0 source (item 7 of
    5.8, `plan.md` section 2, D9); a real run in WP7.3 / phase 8 must confirm them. Until then an unknown final event is a
    workload failure. The local Bob Shell 2.1.0 distribution was moved to `jchaos/bobshell/` (owner instruction, 2026-12-02),
    which is ignored by `.gitignore`. Tracked as the WP7.3 real-run checklist in `plan.md` (owner decision, 2026-12-03).
11. Should `ContainerSupervisor.launch` also check `dispatch_paused_until`? It does not: the dispatcher decides what to
    launch. **Answered in WP3.3:** `Dispatcher.dispatch` reads the `PAUSE` file, `dispatch_paused` and
    `dispatch_paused_until` (`DispatchRules.isPaused`); the supervisor still does not check them and a direct
    `launch` call is not stopped by a pause.
12. ~~Migrate to Quarkus 4.0.1 (stable major; clears the MEDIUM CVE-2026-118259, due 2027-03-02)?~~ **Resolved 2026-12-03
    (owner decision): migrated to 4.0.1, MEDIUM cleared, tests green (5.9).** ~~Open sub-point: the Quarkus 4 module-name
    build WARN cannot be silenced without a `module-info.java` (5.9); accepted unless the owner wants that.~~ **Resolved
    2026-12-03 (owner decision): accept the WARN, no `module-info.java`;** revisit only if a future Quarkus release makes
    it an error or offers a switch (recorded in `plan.md` section 5).

## 8. Notes from the review (not blocking)

* **Test notes (F8).** (b) `ReleaseRecordsJsonTest`, (c) and (d) and (e) `ConfigBootTest`, and (f)
  `SqliteStateStoreTest.clearsColumnsWithTheNullSentinel` are done. **(a) is done (2026-11-27, `store/SchemaColumnsTest`):**
  every row record and every patch `Column` enum matches the columns of the migrated schema (the DDL itself is compared
  with the document by `SchemaMigrationTest`, and the `CHECK` lists by `EventCatalogueTest`).
* **Logging (F15).** Done in WP1.6: JSON console log on stderr and, in `%prod`, a JSON file
  `$JCHAOS_HOME/logs/jchaosd.log`, rotated daily and at 10 MB, both through the redact filter. Retention (2026-11-27):
  `max-backup-index` counts the files of one day, not days, so Quarkus never deletes old days. `ops.LogRetention` now
  deletes rotated files dated more than 90 days before the current UTC date (startup, then every 24 hours). Time zone:
  the JVM runs in UTC. `DaemonLifecycle.start` refuses any other default zone, and the launch passes
  `-Duser.timezone=UTC` (architecture 10.2). Verified on the jar (2026-11-27): without the flag under
  `TZ=Europe/Berlin` the daemon exits 1 with the message; with the flag the log timestamps end in `Z`. ~~Open: the
  per-day `max-backup-index` value (currently 90, which allows about 900 MB per day at 10 MB).~~ **Resolved 2026-12-03
  (owner decision): `max-backup-index=10`** (at most 100 MB per day; the oldest files of a runaway day are dropped;
  days are still deleted by date after 90 days). Changed in `application.properties` and `observability.md` (12).
* **Small notes (F16).** ~~`Ulid.isValid` is stricter than the 14.4 command `id` pattern (a first character above `7` is
  rejected).~~ **Resolved 2026-12-02 (D5, owner decision):** the doc pattern was tightened to the ULID rule,
  `^[0-7][0-9A-HJKMNP-TV-Z]{25}$` (14.4); `Ulid.isValid` is unchanged, and `UlidTest.agreesWithTheCommandIdPatternOfTheDocument`
  reads the pattern from `data-formats.md` and checks that both accept the same strings. `findIssueByMarker` can match a
  PR, because the same `BackportMarker` is on the issue and the PR (WP3.1 must filter). `updatePull` has no caller in
  the docs. An invalid `scan.cron` is not checked at boot (WP3.2). `Secrets` is in no document.
* WireMock and Awaitility are on the classpath and unused so far.

## 9. Next steps, in order

Phase 1 is done and committed (`07a8818dae`). Phase 2 is committed (`e00a7bd024`). Phase 3 is committed (`038c8f9e9c`). Phase 4 (WP4.1 to WP4.7) and Phase 5 (WP5.1 to WP5.5) are complete and tested (967 in-process tests, 979 with `-Pe2e`).

1. **Phase 6 (Recovery hardening), DONE; gate passed (details in 5.15).** Follow-ups to list in section 7 when Phase 7 starts: the Dispatcher does not check `limits.min-free-gb`; `MergeTrain` never uses `MERGING`; fake gateway versus WireMock; WP6.1 to WP6.4 decisions; kills inside a SQLite transaction or a git command are not simulated (5.15, WP6.4 decision 1).
   - **WP6.1:** Recovery pass steps 1 to 5 and 7: `boot_id` detection, SQLite integrity check and marker rebuild, job lease restoration, restoration of unpushed intake refs from `result.bundle` if mirror was re-cloned, sweep of orphan intake refs (`IntakeRepository.listIntakeRefs` / cleanup).
   - **WP6.2 (done, 1020 tests green):** GitHub reconciliation: one test per row of the 3.4.4 table, seeded in SQLite and the in-process fake gateway (decision 10; reconciliation of missing remote branches, PRs, comments, labels, tags, stage-mode skipping).
   - **WP6.3 (done, 1055 tests green):** Graceful shutdown with `INTERRUPTED` job requeue, daily backups (7 copies kept), disk guard collection (`DiskGuard.collect` pruning finished worktrees, job directories of terminal jobs, ccache, and mirror `git gc --prune=30.days.ago`); decisions in 5.15.
   - **WP6.4 (done, 1103 tests green with `-Pe2e`):** Kill-and-restart tests: a simulated kill before and after every GitHub-changing call of a pipeline-and-release run, plus random multi-kill runs, each ending with no duplicate GitHub object and the state of the uninterrupted run; found and fixed two recovery gaps (merge aftermath, release report order).
2. **Phase 7 (Real agent assets - parallel track after phase 2):**
   - **WP7.1 (DONE, 2026-12-09):** `Dockerfile.agent`, build wrapper `scripts/build-agent-image.sh`, operator archives (`boot-jdk.tar.gz`, `jtreg.zip`, `ccache.tar.xz`) with checksums in `SHA256SUMS`. Switched base to Fedora minimal to include all OpenJDK `-devel` packages; built `jchaos-agent:2.1.0-20261209.1`.
   - **WP7.2 (DONE, 2026-12-09):** Egress proxy (`jchaos/proxy/`), `jchaos/systemd/jchaosd.service` and `jchaos-proxy.service`, `jchaos/docs/runbook.md`, verified with real rootless Podman and the real agent image (`jchaosctl doctor` PASS).
   - **WP7.3 (DONE, 2026-12-09):** Captured real Bob signatures (invalid key, turn limits), verified proxy routing to `api.us-east.bob.ibm.com`, verified skill symlink resolution (`jchaos-job-contract` ingested via `use_skill`), confirmed `stats.session_costs` reporting in Bobcoins.
   - **Container layout under `/workspace` (DONE, 2026-12-09):** Bob starts in `/workspace` and cannot read files outside it, so everything the agent touches now lives below it: `/workspace/jdk` (was `/workspace`), `/workspace/job` (was `/job`), `/workspace/ccache` (was `/ccache`) and `/workspace/skills` (was `/opt/jchaos/skills`, baked into the image; `~/.bob/skills` links to it). `/opt/jchaos/{scripts,prompts}`, the Boot JDK and jtreg stay under `/opt`. `--workdir` is still `/workspace`; `agent-entrypoint.sh` runs git in `/workspace/jdk`. Test hooks: `WORKSPACE_DIR`, `JDK_DIR` (default `$WORKSPACE_DIR/jdk`), `JOB_DIR` (default `$WORKSPACE_DIR/job`). Both Dockerfiles create the mount points, so the image must be rebuilt. Earlier entries in this file keep the old paths as history.
   - **WP7.4 (DONE, 2026-12-10):** Every job kind run by hand in the real image on real `openjdk/jdk` commits (triage, author, review, fix, release): all `result.json` files schema-valid, bundles verify, `release.sh` passes and fails as specified. Fixed the unreadable `/opt/jtreg` (new image `jchaos-agent:2.1.0-20261210.1`). Three owner decisions are open (multicast tests, commit-message findings, reviewer early exit); see the handoff block in 5.16.
3. **Phase 8 (Acceptance - operator-led):**
   - **WP8.1:** Stage smoke (10 steps of section 13.8).
   - **WP8.2:** Production prerequisites and repository settings verification.
   - **WP8.3:** Rehearsal on a scratch fork with throwaway `master` and real token/key.
   - **WP8.4:** Canary promotion on `jiekang/jchaos` (`limits.max-containers=1`).
   - **WP8.5:** Observe first scheduled release and close remaining open items in `plan.md`.

## 10. Documents map

* `jchaos/docs/architecture.md` and `jchaos/docs/architecture/*.md`: the contract. Section numbers in code comments
  refer to them (3.x daemon design, 4.x state model, 5.x jobs, 7.x containers, 8.x PR lifecycle, 9 git, 10 config and
  operations, 11 security, 12 observability, 14 data formats).
* `jchaos/docs/implementation.md`: package layout (13.1.1), rules for workers (13.5), WP catalogue (13.6), kickoff
  prompt (13.10).
* `jchaos/docs/plan.md`: open items.
* `jchaos/skills/`: agent skills and the job and result JSON schemas. The schemas are validated against and copied to
  the classpath at build time (WP1.5); the skill texts themselves are phase 7 material.
