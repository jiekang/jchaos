# jchaos implementation progress log

> **Design gate closed (2026-11-23).** The owner closed the gate after the review of section 5.3 and asked for the rest
> of phase 1. **Phase 1 is complete and committed** (WP1.1 to WP1.6, plus the early-start items WP5.1 and WP5.4): see
> section 1, the handoff notes of section 5.4 and the gate record of section 5.6. **Phase 2 (WP2.1 to WP2.7) is implemented
> and awaits the owner's review** (sections 5.7 and 5.8, "Decisions to review"); nothing of it is committed. The contracts
> are frozen: a change to a contract signature needs the owner's approval (the phase 2 additions are listed in 5.8).

This file is for agents and people who resume the implementation. It records what is done, what was decided, and what
to do next. It does not replace the contract: the documents in `jchaos/docs/` stay authoritative, and the rules of
`jchaos/docs/implementation.md` section 13.5 apply. Update this file at the end of every work package (WP) or session.

Last updated: 2026-12-02 (D6 dependency scan, section 5.9; phase 2 implemented, section 5.8). Branch: `jchaos`. Commits made by the owner:
`3acd72cc40` (WP0 to WP1.2), `07a8818dae` (phase 1: WP1.3 to WP1.6, WP5.1, WP5.4, security fixes) and `acad7c3428`
(log retention, `SchemaColumnsTest`). The working tree holds the uncommitted phase 2 work, plus the untracked `fosdem-cfp.md`, which is not
part of jchaos (and `docs/chaos.log`, which changed outside these sessions). Any further commit needs the footer `Assisted-by: IBM Bob <version>`.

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
| 2 | 2.4 `BobOutcomeClassifier` | Done, tested against fixtures of the `bob.jsonl` shape **read from the Bob Shell 2.1.0 source, not run** (5.8 item 7, D9) |
| 2 | 2.5 `ContainerSupervisor` (launch, tick, reap, retry, sweep) | Done, tested. **Not scheduled**: phase 3 owns the loop (5.8) |
| 2 | 2.6 e2e profile with real rootless Podman | Done: 11 scenarios green with `-Pe2e` (5.8). The egress proxy is not covered |
| 3 to 8 | Everything else | Not started. **Phase 3 is next**, after the owner's review of phase 2 |

The owner's instructions were "close the design gate and continue implementation of all remaining phase 1 steps", then
"begin implementation of phase 2" and "carry on with phase 2; I will review everything at the end of the phase; make
decisions as you see fit but record them for my review". The decisions are in 5.7 and 5.8.

## 2. How to build and verify

```
cd jchaos/daemon && ./mvnw -B -ntp verify
```

* Run it from `jchaos/daemon/`. The wrapper lives there, so the doc's `./mvnw -f jchaos/daemon/pom.xml` form does not
  apply.
* Last result (2026-11-27, after the commits): **BUILD SUCCESS, 288 tests (266 at the end of phase 1, +14 for the security review, section 5.5, +8 for log retention and `SchemaColumnsTest`), 0 failures, no compiler warning**. The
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
| Quarkus platform | 3.40.2 | Latest 3.x (2026-12-02; was 3.40.1.2). **4.0.1 is stable now** (4.0.0.CR1 was a candidate at the first pin): a major, migration is an open decision (5.9). Test artifact is `quarkus-junit` (not `quarkus-junit5`) |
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
| `github` | `Markers` (implemented, golden tests), `Labels` (no human labels, see 5.3); contracts: `GitHubGateway`, `GatewayOperation`, `OpContext`, `Created`, `Conditional`, snapshots (`IssueSnapshot`, `PullSnapshot`, `ReviewSnapshot`, `WorkflowRun`, `WorkflowJob`, `RateLimit`), `IssueUpdate`, `MergeResult`, `PushResult`, `UpdateBranchResult`, exceptions (`StageModeException`, `RateLimitedException`, `GitHubUnavailableException`, `RefNotAllowedException`) | Contracts only (WP3.1 implements) |
| `release` | `ReleaseState`, `BumpState`, `ReleaseRecord`, `ReleaseBumpRecord` (JSON shapes of the `release:<tag>` and `release_bump:<tag>` sync keys); `Schedule`, `ScheduledRelease` (the due rule, WP5.1) | Schedule implemented; version bump, cut, verify and tag are phase 5 |
| `result` | `JobInput`, `JobResult`, `Outcome`, `JobContract` (schema validation), `ResultChecker` (the checks of 14.3 the schemas cannot express), `ResultContext`, `UpstreamCommits` | Implemented (WP1.5) |
| `ops` | `DaemonLifecycle` (start and stop; runs `GitVersionCheck`, `PodmanCheck`, `ImageCheck`, `EgressProxyCheck` in that order and refuses to start on the first failure), `LogRetention` (deletes rotated log files older than 90 days, at start and every 24 h), `InstanceLock`, `BootId`, `SecretRedactor`, `RedactingLogFilter`; `DoctorCheck` with `DatabaseIntegrityCheck`, `DiskSpaceCheck`, `CredentialsCheck`, `PermissionsCheck` ("file permissions"), `GitVersionCheck`, `PodmanCheck` ("podman"), `ImageCheck` ("image", presence and the `jchaos.bob-version` label), `EgressProxyCheck` ("egress proxy", every `proxy.allowed-hosts` host reachable, `example.org` refused), `MasterSeedCheck` (placeholder, always `SKIPPED`) | Implemented (WP1.6; the Podman, image and egress checks and the startup run: D4, 2026-12-02) |
| `cli` | `JchaosCommand` (`@TopCommand`), `StatusCommand`, `StatusReport`, `DoctorCommand` | Implemented (WP1.6). No other `jchaosctl` command exists yet |
| `scan`, `watch`, `dispatch`, `gate`, `recovery` | `package-info.java` only | Empty |

Outside the Maven module: `jchaos/scripts/release.sh` (WP5.4, executable, `shellcheck` clean), and from phase 2
`jchaos/scripts/agent-entrypoint.sh`, `jchaos/docker/Dockerfile.stub`, `jchaos/docker/stub/bob` and
`jchaos/docker/prompts/*.md` (WP2.3). The real `Dockerfile.agent` is phase 7.

Tests (`src/test/java/jchaos/`), 288 in total (the per-class counts below date from the end of phase 1; section 5.5 lists the additions, and `ops/LogRetentionTest` and `store/SchemaColumnsTest` (2) came after): `ApplicationBootTest` (4); `cli/JchaosctlTest` (2),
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
Open questions:   the exact java -version comparison is still open in plan.md ("Version Check Format"): the rule above
                   is the strict reading of "reports the scheduled version" and ignores the date printed by java.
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
| Security review | Done on 2026-11-26 (5.5, S1 to S10): S1, S2, S4, S6, S9 done, the rest folded into WP2.2, 2.5, 3.1, 3.5. **Dependency vulnerability scan: was DEFERRED by the owner (2026-11-27); run on 2026-12-02 (D6, section 5.9): 0 CRITICAL, 0 HIGH, 1 MEDIUM accepted until the next Quarkus bump (due 2027-03-02)**. The REST client is not a dependency, the enforcer plugin is configured |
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
   digest and uses `registry.redhat.io`) (7.2.2).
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
```

* **The MEDIUM is accepted** until the next Quarkus platform bump; the BOM version is **not overridden** (owner). Path:
  `quarkus-scheduler` -> `quarkus-scheduler-common` -> `opentelemetry-instrumentation-api` 2.28.1 -> `opentelemetry-api`
  1.62.0. Reachability: no OpenTelemetry extension, no HTTP listener, nothing parses a `tracestate` header. **Due
  2027-03-02.** The Quarkus 3.40.2 BOM still has 1.62.0; **4.0.1 has 1.67.0** (clears it).
* **Version check (Maven Central metadata, 2026-12-02).** Up to date: sqlite-jdbc 3.54.1.0, flyway-core 13.13.0,
  json-schema-validator 3.0.9, surefire 3.6.1, enforcer 3.7.0, compiler 3.16.0. **Upgraded now (owner):** Quarkus platform
  3.40.1.2 -> 3.40.2, awaitility 4.3.0 -> 4.4.0, build-helper 3.8.0 -> 3.9.0 (`pom.xml`; the Quarkus comment there is
  updated). Not stable, so not used: assertj 4.0.0-M1 (using 3.27.7), wiremock 4.0.0-beta.44 (3.13.2), resources plugin
  4.0.0-beta-2 (3.5.0), compiler plugin 4.0.0-beta-5.
* **OPEN (owner, phase 3 decision): Quarkus 4.0.1 migration.** It is stable now (4.0.0.CR1 was the only 4.x when we pinned),
  a major version with its own migration work; it would clear the MEDIUM. Not applied.
* **Validation.** `./mvnw -B -ntp verify` (online, fetched the new artifacts) and `-Pe2e test-compile` (build-helper 3.9.0
  runs) green; then `./mvnw -B -ntp -o verify`: BUILD SUCCESS, 601 tests, 0 failures, 0 skipped, no new warning (the one
  Quarkus `argLine` note was there before). The e2e scenarios themselves (real Podman) were not re-run: only the
  build-helper and awaitility versions changed and no e2e code did.
* **Not covered by this scan:** test-scope jars (assertj, wiremock, awaitility, quarkus-junit; not shipped), the Maven
  plugins, the wrapper (checksums are pinned and checked, section 3) and container images (the stub image is test-only;
  the real `Dockerfile.agent` of phase 7 must be scanned with `trivy image` before deployment, security rule 2).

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
4. ~~`StateReader` has no lookup "was command id X applied?" (14.4 requires idempotent command application).~~
   **Resolved 2026-12-02 (D5, owner decisions): reading A.** `boolean StateReader.commandApplied(String commandId)` was
   added (contract change, approved): `SELECT 1 FROM events WHERE type = 'command_applied' AND
   json_extract(detail_json, '$.id') = ?` in `SqlReader`, so `SqliteStateStore`, the writer and `ReadOnlyState` all have
   it. No schema change (no index, table, event type or sync key: the `command_applied` events are one per operator
   command, so the scan over `events_type` is small). Only `command_applied` ids count; a `command_rejected` id does not,
   and a crash between a `command_rejected` event and the file move may write a second `command_rejected` for the same
   `id`, which is accepted. Docs: `data-formats.md` 14.4 (the lookup, the crash replay, the rejected rule, the ULID rule).
   Code: `StateReader`, `SqlReader`; tests: `SqliteStateStoreTest.commandAppliedIsTrueOnlyForAnAppliedCommandId`.
   No other implementer or fake of `StateReader` exists (`IntentTest` uses a `Proxy`). The supervisor tick that reads the
   `commands/` files and calls it is still to be written (WP3.x, with the command mechanism of 14.4).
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
8. `java -version` comparison of `release.sh` (plan.md "Version Check Format"): see the WP5.4 handoff. The Bob side of
   the version question (D9, 2026-12-02): `bob --version` prints `2.1.0` and, on a second line, `commit: 8afc0007b`; the
   image label `jchaos.bob-version` should hold the first line (`plan.md` "Version label"); `ImageCheck` only requires a
   non-blank label and parses nothing, so no code depends on the format. The Dockerfile sets it in phase 7.
9. Phase 2 decisions for review: the 15 items of 5.8. The ones most likely to need a change: ~~4 (skills baked into the
   image rather than mounted)~~ (**resolved 2026-12-02: the owner kept them baked in**), ~~8 (3 free retries per job, no
   alert yet)~~ (**resolved 2026-12-02: alert issue opening deferred to Phase 4 alerting subsystem; per-job free retry cap removed entirely**), and ~~9 (job directory kept after success)~~ (**resolved 2026-12-02: kept for the new `retention.job-logs`, 14d, swept by the supervisor; retries still delete earlier logs; the disk guard may prune early (WP6.3)**).
10. The real `bob.jsonl` event shapes and error signatures are known only from the Bob Shell 2.1.0 source (item 7 of
    5.8, `plan.md` section 2, D9); a real run in WP7.3 / phase 8 must confirm them. Until then an unknown final event is a
    workload failure. The local Bob Shell 2.1.0 distribution was moved to `jchaos/bobshell/` (owner instruction, 2026-12-02),
    which is ignored by `.gitignore`.
11. Should `ContainerSupervisor.launch` also check `dispatch_paused_until`? It does not: the dispatcher decides what to
    launch (phase 3). Stated here so that phase 3 does not assume the supervisor refuses during a pause.
12. Migrate to Quarkus 4.0.1 (stable major; clears the MEDIUM CVE-2026-118259, due 2027-03-02)? Phase 3 decision (D6, 5.9).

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
  `TZ=Europe/Berlin` the daemon exits 1 with the message; with the flag the log timestamps end in `Z`. Open: the
  per-day `max-backup-index` value (currently 90, which allows about 900 MB per day at 10 MB).
* **Small notes (F16).** ~~`Ulid.isValid` is stricter than the 14.4 command `id` pattern (a first character above `7` is
  rejected).~~ **Resolved 2026-12-02 (D5, owner decision):** the doc pattern was tightened to the ULID rule,
  `^[0-7][0-9A-HJKMNP-TV-Z]{25}$` (14.4); `Ulid.isValid` is unchanged, and `UlidTest.agreesWithTheCommandIdPatternOfTheDocument`
  reads the pattern from `data-formats.md` and checks that both accept the same strings. `findIssueByMarker` can match a
  PR, because the same `BackportMarker` is on the issue and the PR (WP3.1 must filter). `updatePull` has no caller in
  the docs. An invalid `scan.cron` is not checked at boot (WP3.2). `Secrets` is in no document.
* WireMock and Awaitility are on the classpath and unused so far.

## 9. Next steps, in order

Phase 1 is done and committed (gate record: 5.6). Phase 2 is implemented and waits for the owner's review and commit (5.8).

0. **Still open from the gate review:**
   * ~~Section 7 item 4: decide whether `StateReader.commandApplied(String)` is added.~~ Done (D5): added, with the
     `json_extract` lookup over `command_applied` events. The ULID pattern of 14.4 was tightened with it.
   * ~~Section 7 item 7: `SuccessExitStatus=143` and `UMask=0077` for the systemd unit, when the unit file is written.~~
     Done (D7): docs updated with full user unit specification and limits; unit file creation assigned to WP7.2.
   * ~~Run the dependency vulnerability scan that was deferred (5.6) before the phase 2 security review row.~~ Done
     (D6, 5.9): the row can pass. Open from it: the MEDIUM CVE-2026-118259 (due 2027-03-02) and the Quarkus 4.0.1
     migration decision.
   * Check early that rootless Podman and the `e2e` profile work here (Podman 5.8.9, git 2.56.1 were seen; the git
     check of WP2.7 needs 2.45.1 or later).
   * ~~`DaemonLifecycle` should run the doctor checks at startup once the phase 2 checks exist.~~ Done (D4): git,
     Podman, image and egress run at startup and are fatal. The token scopes and clock checks join in WP3.1.

1. **Finish phase 2** (after the owner's review): remaining small items resolved on 2026-12-02 (alert trigger edit confirmed,
   mirror re-clone unpushed intake ref recovery from `result.bundle` decided, example ULID fixed in `data-formats.md` and
   `JobContractTest`, `bob-2.1.0` moved to `jchaos/bobshell/`, reference clones / userns / key redaction / stub base
   confirmed by owner as final architecture). Then **phase 3** (13.6): the dispatcher calls
   `ContainerSupervisor.launch` and owns the `tick()` loop (the lease, `dispatch_paused_until` and candidate `failed` are
   its business, 5.8).
   * **D9 leftovers for WP7.2/WP7.3** (a real Bob run, never with the key in a log): capture a real `bob.jsonl`, the
     container stderr and exit codes of a normal run, a limit, a bad key and a blocked network; confirm that
     `--max-turns` and `--max-cost` (the entrypoint turns the daemon's own `BOB_MAX_TURNS`/`BOB_MAX_COST` into them) stop
     the run as the 2.1.0 source says, the unit of `session_costs`, `HTTPS_PROXY` through the real proxy and whether more
     hosts are needed, a symlinked `~/.bob/skills`, and the `jchaos.bob-version` label. Then replace the fixtures.
2. Then phases 3 to 8 per 13.6. WP5.2 (version bump) can start any time: it needs the `Schedule` of WP5.1 plus a
   "next unreleased entry" method.
3. Before reporting any WP done: run `./mvnw -B -ntp verify` (no warning), add the handoff note (13.5.7) to this file,
   and keep the security rules in mind (latest stable dependencies, no secrets in code, logs or events, no listeners,
   TLS always verified, explicit timeouts). Any doc change still needs the owner's approval; if a doc is ambiguous, stop
   that item and report it. A new event type or sync key goes into the document first, then the code.

## 10. Documents map

* `jchaos/docs/architecture.md` and `jchaos/docs/architecture/*.md`: the contract. Section numbers in code comments
  refer to them (3.x daemon design, 4.x state model, 5.x jobs, 7.x containers, 8.x PR lifecycle, 9 git, 10 config and
  operations, 11 security, 12 observability, 14 data formats).
* `jchaos/docs/implementation.md`: package layout (13.1.1), rules for workers (13.5), WP catalogue (13.6), kickoff
  prompt (13.10).
* `jchaos/docs/plan.md`: open items.
* `jchaos/skills/`: agent skills and the job and result JSON schemas. The schemas are validated against and copied to
  the classpath at build time (WP1.5); the skill texts themselves are phase 7 material.
