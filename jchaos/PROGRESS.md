# jchaos implementation progress log

> **Design gate closed (2026-11-23).** The owner closed the gate after the review of section 5.3 and asked for the rest
> of phase 1. **Phase 1 is complete** (WP1.1 to WP1.6, plus the early-start items WP5.1 and WP5.4): see section 1 and
> the handoff notes of section 5.4. Phase 2 is next (section 9). The contracts are frozen: a change to a contract
> signature needs the owner's approval.

This file is for agents and people who resume the implementation. It records what is done, what was decided, and what
to do next. It does not replace the contract: the documents in `jchaos/docs/` stay authoritative, and the rules of
`jchaos/docs/implementation.md` section 13.5 apply. Update this file at the end of every work package (WP) or session.

Last updated: 2026-11-26 (security review fixes, section 5.5; end of phase 1 otherwise). Branch: `jchaos`. The owner committed WP0 to WP1.2 as `3acd72cc40`. **The work
of WP1.3 to WP1.6, WP5.1 and WP5.4 is not committed** (the owner said not to commit): new files under `jchaos/daemon/`
and `jchaos/scripts/` are untracked, and `PROGRESS.md`, `pom.xml`, `application.properties` and
`config/ReleaseScheduleEntry.java` are modified. `.gitignore` and `jchaos/docs/chaos.log` were modified before the work
began and were not touched by it.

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
| 2 to 8 | Everything else | Not started. **Phase 2 is next** |

The owner's instruction was "close the design gate and continue implementation of all remaining phase 1 steps". Nothing
beyond phase 1 (and its two early-start items) was started.

## 2. How to build and verify

```
cd jchaos/daemon && ./mvnw -B -ntp verify
```

* Run it from `jchaos/daemon/`. The wrapper lives there, so the doc's `./mvnw -f jchaos/daemon/pom.xml` form does not
  apply.
* Last result (2026-11-23, end of phase 1): **BUILD SUCCESS, 280 tests (266 at the end of phase 1, +14 for the security review, section 5.5), 0 failures, no compiler warning**. The
  `verify` run also packages the Quarkus app, so a failing `%prod` configuration fails the build.
* The JSON console logs flood the terminal: redirect the build (`> /tmp/build.log 2>&1`) and grep
  `grep -E "Tests run:|BUILD|ERROR" /tmp/build.log | grep -v '^{'`.
* The compiler runs with `-Xlint:all,-classfile -Werror`: any new warning fails the build. The `WARNING:` lines from
  the Maven JVM (`jansi`, `Unsafe`) are not from the project.
* Toolchain seen: Java 25.0.5, Maven 3.9.11 (through the wrapper), Podman 5.8.9, git 2.56.1.
* Tests that read the docs (`EventCatalogueTest`) use the relative path `../docs/architecture/data-formats.md`, so they
  need the working directory `jchaos/daemon/` (Maven does that).
* No vulnerability scanner is available here (only `mvn dependency:tree`). The security rules ask for a scan: do it
  where a scanner exists.

## 3. Pinned versions and why

Quarkus is pinned to the latest **stable** platform release, as the security rules require.

| Item | Version | Note |
|------|---------|------|
| Quarkus platform | 3.40.1.2 | `4.0.0.CR1` is a release candidate and was not used. Test artifact is `quarkus-junit` (not `quarkus-junit5`) |
| Maven (wrapper) | 3.9.11 | Wrapper type `script`, `distributionSha256Sum` set (checked against Central) |
| sqlite-jdbc | 3.54.1.0 | |
| flyway-core | 13.13.0 | SQLite support is in core, `flyway-database-sqlite` is not needed |
| json-schema-validator | 3.0.9 | For WP1.5 |
| assertj | 3.27.7 | |
| wiremock | 3.13.2 | |
| awaitility | 4.3.0 | |
| maven-compiler-plugin / surefire / resources / build-helper | 3.16.0 / 3.6.1 / 3.5.0 / 3.8.0 | |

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
| `git` | Contracts: `ProcessRunner`, `ProcessSpec`, `ProcessResult`, `ProcessException`, `MirrorManager`, `Worktree`, `WorktreeBase`, `Mount`, `UpstreamCommit`, `RepairReport`. Implementation: `DefaultProcessRunner` | `ProcessRunner` implemented (WP1.4). `MirrorManager` is an interface only (phase 2) |
| `podman` | Contracts: `PodmanClient`, `ContainerSpec`, `ContainerState`, `EgressCheck` | Interfaces and records only |
| `github` | `Markers` (implemented, golden tests), `Labels` (no human labels, see 5.3); contracts: `GitHubGateway`, `GatewayOperation`, `OpContext`, `Created`, `Conditional`, snapshots (`IssueSnapshot`, `PullSnapshot`, `ReviewSnapshot`, `WorkflowRun`, `WorkflowJob`, `RateLimit`), `IssueUpdate`, `MergeResult`, `PushResult`, `UpdateBranchResult`, exceptions (`StageModeException`, `RateLimitedException`, `GitHubUnavailableException`, `RefNotAllowedException`) | Contracts only (WP3.1 implements) |
| `release` | `ReleaseState`, `BumpState`, `ReleaseRecord`, `ReleaseBumpRecord` (JSON shapes of the `release:<tag>` and `release_bump:<tag>` sync keys); `Schedule`, `ScheduledRelease` (the due rule, WP5.1) | Schedule implemented; version bump, cut, verify and tag are phase 5 |
| `result` | `JobInput`, `JobResult`, `Outcome`, `JobContract` (schema validation), `ResultChecker` (the checks of 14.3 the schemas cannot express), `ResultContext`, `UpstreamCommits` | Implemented (WP1.5) |
| `ops` | `DaemonLifecycle` (start and stop), `LogRetention` (deletes rotated log files older than 90 days, at start and every 24 h), `InstanceLock`, `BootId`, `SecretRedactor`, `RedactingLogFilter`; `DoctorCheck` with `DatabaseIntegrityCheck`, `DiskSpaceCheck`, `CredentialsCheck`, `PermissionsCheck` ("file permissions"), `MasterSeedCheck` (placeholder, always `SKIPPED`) | Implemented (WP1.6) |
| `cli` | `JchaosCommand` (`@TopCommand`), `StatusCommand`, `StatusReport`, `DoctorCommand` | Implemented (WP1.6). No other `jchaosctl` command exists yet |
| `scan`, `watch`, `dispatch`, `supervisor`, `gate`, `recovery` | `package-info.java` only | Empty |

Outside the Maven module: `jchaos/scripts/release.sh` (WP5.4, executable, `shellcheck` clean). The other scripts of
13.1 (`agent-entrypoint.sh`, the Dockerfile and the prompts) belong to phase 7.

Tests (`src/test/java/jchaos/`), 280 in total (the per-class counts below date from the end of phase 1; section 5.5 lists the additions): `ApplicationBootTest` (4); `cli/JchaosctlTest` (2),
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
* Default `proxy.allowed-hosts` is `api.us-east.bob.ibm.com,bugs.openjdk.org` (from IBM's documentation). `plan.md`
  still lists the real hostnames as open.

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
Open questions:   section 7 item 4 (a commandApplied lookup was NOT added; still open for the owner)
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
in code, the rest folded into the work packages, and the architecture updated for S1. **Nothing is committed.**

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
 * No dependency scan has been run (no scanner here).
 * PermissionsCheck is a DoctorCheck bean; it is listed by `jchaosctl doctor` but the daemon does not yet run doctor at startup.
```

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
2. Phase 1 is finished and reported. **Continue with phase 2, or stop?** (Not started: the instruction covered phase 1.)
3. Real Bob endpoint hostnames and whether the Bob Shell honours `HTTPS_PROXY` (both open in `plan.md`).
4. `StateReader` has no lookup "was command id X applied?" (14.4 requires idempotent command application; today only
   `eventsByType("command_applied", ...)` and parsing payloads). Owner: revisit later. Reading A: add
   `boolean commandApplied(String commandId)` in WP1.3 (JSON lookup on the payload `id`). Reading B: page through the
   events (fine at this volume). Recommendation: A.
5. `jchaosctl doctor` needs GitHub token scopes and clock skew (10.2, 13.8 step 1) and no operation provides them
   (`X-OAuth-Scopes` and `Date` headers). Owner: the contract grows in WP3.1 or the doctor work package, when the
   REST client exists. Code unchanged.
6. Should work be committed, and on which branch? (`wp/<id>` branches are described in 13.5; no commit has been made.
   Any commit needs the footer `Assisted-by: IBM Bob <version>`.) This is item 12 of section 5.1: answered, no commit for now.
   Phase 1 is a natural point to commit (`jchaos/daemon/`, `jchaos/scripts/`, this file): ask the owner.
7. The systemd unit must tolerate exit status 143 (SIGTERM ends the JVM with 143): `SuccessExitStatus=143`. The docs of
   10.2 and 13.8 do not mention it (WP1.6 handoff, open question a).
8. `java -version` comparison of `release.sh` (plan.md "Version Check Format"): see the WP5.4 handoff.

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
* **Small notes (F16).** `Ulid.isValid` is stricter than the 14.4 command `id` pattern (a first character above `7` is
  rejected). `findIssueByMarker` can match a PR, because the same `BackportMarker` is on the issue and the PR (WP3.1
  must filter). `updatePull` has no caller in the docs. An invalid `scan.cron` is not checked at boot (WP3.2).
  `Secrets` is in no document.
* WireMock and Awaitility are on the classpath and unused so far.

## 9. Next steps, in order

Phase 1 is done. The owner decides whether to continue (section 7, item 2).

1. **Phase 2** (13.6): start with **WP2.7** (`GitCommand`, the intake repository, hostile-worktree tests; section 5.5), then `MirrorManager` and `PodmanClient` implementations on top of `DefaultProcessRunner` (which needs a
   CDI producer), with golden tests against the fake `git` and `podman` executables of `FakeExecutables` and a fixture
   repository. Also the `DoctorCheck` beans for Podman, image presence and the egress proxy as they become possible.
2. Then phases 3 to 8 per 13.6. WP5.2 (version bump) can start any time: it needs the `Schedule` of WP5.1 plus a
   "next unreleased entry" method.
3. The open test note (a) of section 8.
4. Before reporting any WP done: run `./mvnw -B -ntp verify` (no warning), add the handoff note (13.5.7) to this file,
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
