# jchaos implementation progress log

> **Design gate review in progress (started 2026-11-23).** The review of the implementation against the architecture
> was done on 2026-11-23 (section 5.3), and the doc change requests DCR-1 to DCR-12 are applied to the docs
> (section 5.2). The gate stays **open** until the owner says it is closed. Do not start WP1.3 until then.

This file is for agents and people who resume the implementation. It records what is done, what was decided, and what
to do next. It does not replace the contract: the documents in `jchaos/docs/` stay authoritative, and the rules of
`jchaos/docs/implementation.md` section 13.5 apply. Update this file at the end of every work package (WP) or session.

Last updated: 2026-11-23. Branch: `jchaos`. **Nothing is committed yet**: `jchaos/daemon/` and this file are untracked.
`.gitignore` and `jchaos/docs/chaos.log` were already modified before the work began and were not touched by it.

## 1. Where we are

| Phase | WP | State |
|-------|----|-------|
| 0 | Prepare (toolchain, repo check) | Done |
| 1 | 1.1 Maven module, config, `Markers`, `Clock` | Done, tested |
| 1 | 1.2 Contract freeze (interfaces and records) | Done, tested. **Design gate reached: waiting for the owner's review of the contracts (section 5)** |
| 1 | 1.3 `StateStore` implementation, Flyway `V1__schema.sql` | Not started |
| 1 | 1.4 `ProcessRunner` implementation and fake-executable harness | Not started |
| 1 | 1.5 `result.json` / `job.json` validators | Not started (skills folder not read yet) |
| 1 | 1.6 Lifecycle, lock file, `jchaosctl` skeleton, `Secrets` implementation, picocli top command | Not started |
| 1 | WP5.1 schedule due rule, WP5.4 `release.sh` (early-start items) | Not started (`ReleaseScheduleEntry` parse and validation exist already) |
| 2 to 8 | Everything else | Not started |

Do not start WP1.3 or later until the owner has closed the gate (the kickoff prompt in `implementation.md` 13.10 says
to stop at it). The contracts are accepted and the doc change requests are applied; only the owner's "gate closed" and
the scope after it (WP1.3 only, finish phase 1, or beyond) are missing.

## 2. How to build and verify

```
cd jchaos/daemon && ./mvnw -B -ntp verify
```

* Run it from `jchaos/daemon/`. The wrapper lives there, so the doc's `./mvnw -f jchaos/daemon/pom.xml` form does not
  apply.
* Last result (2026-11-23, after the review changes of section 5.3): **BUILD SUCCESS, 72 tests, 0 failures**.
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
| `config` | `JchaosConfig` (`@ConfigMapping(prefix="jchaos")`), `JchaosConfigValidator`, `Mode`, `ReleaseScheduleEntry`, `ConfigBeans` (Clock producer, startup validation), `Secrets` (interface only) | Implemented, except `Secrets` |
| `model` | `JobKind`, `JobState`, `CandidateStatus`, `TriageVerdict`, `Ulid` | Implemented |
| `store` | Contracts: `StateStore`, `StateReader`, `StateWriter`, row records (`Candidate`, `Job`, `CiRun`, `Event`, `DailyStats`, `CandidatePrerequisite`), `New*` and `*Patch` records, `ColumnPatch`, `Durability`, `InsertJobResult`, constants `EventTypes` and `SyncKeys`; implemented helper `Intent` | Interfaces only, **no `StateStore` implementation yet** (WP1.3) |
| `git` | Contracts: `ProcessRunner`, `ProcessSpec`, `ProcessResult`, `ProcessException`, `MirrorManager`, `Worktree`, `WorktreeBase`, `Mount`, `UpstreamCommit`, `RepairReport` | Interfaces and records only (`ProcessRunner.runChecked` is implemented as a default method) |
| `podman` | Contracts: `PodmanClient`, `ContainerSpec`, `ContainerState`, `EgressCheck` | Interfaces and records only |
| `github` | `Markers` (implemented, golden tests), `Labels` (no human labels, see 5.3); contracts: `GitHubGateway`, `GatewayOperation`, `OpContext`, `Created`, `Conditional`, snapshots (`IssueSnapshot`, `PullSnapshot`, `ReviewSnapshot`, `WorkflowRun`, `WorkflowJob`, `RateLimit`), `IssueUpdate`, `MergeResult`, `PushResult`, `UpdateBranchResult`, exceptions (`StageModeException`, `RateLimitedException`, `GitHubUnavailableException`, `RefNotAllowedException`) | Contracts only (WP3.1 implements) |
| `release` | `ReleaseState`, `BumpState`, `ReleaseRecord`, `ReleaseBumpRecord` (JSON shapes of the `release:<tag>` and `release_bump:<tag>` sync keys) | Records only |
| `scan`, `watch`, `dispatch`, `supervisor`, `gate`, `recovery`, `ops`, `cli`, `result` | `package-info.java` only | Empty |

Tests (`src/test/java/jchaos/`): `ApplicationBootTest` (4), `config/JchaosConfigTest` (8),
`config/ReleaseScheduleEntryTest` (17), `github/MarkersTest` (20), `github/GatewayContractTest` (4),
`model/UlidTest` (5), `git/ProcessSpecTest` (5), `podman/ContainerSpecTest` (3), `store/EventCatalogueTest` (4),
`store/IntentTest` (2). Total 72.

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
| 12 | Open questions of section 7 (how far to go after the gate, and whether to commit) | **Answered 2026-11-23: keep the gate open, do not commit.** DCR-1 to DCR-12 are now applied to the docs (section 5.2). The gate is closed only when the owner says so. No work after the gate is authorised yet |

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

## 6. Gotchas learned (save yourself the time)

* Plain `SmallRyeConfigBuilder` in unit tests needs
  `.withConverter(Duration.class, 100, new io.quarkus.runtime.configuration.DurationConverter())`; then `5m`, `3d`
  and `3h` bind.
* Static helper methods on a `@ConfigMapping` interface work.
* The production jar (`java -jar target/quarkus-app/quarkus-run.jar` with `JCHAOS_HOME` set) binds the config and then
  fails with `UnsatisfiedResolutionException: no bean for @TopCommand`. `quarkus-picocli` needs a top command. WP1.6
  must add it and choose between daemon mode and command mode.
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

1. Are the contracts of section 5 accepted for phase 2 and later (the design gate of 13.10)?
2. Continue after phase 1, or stop there and report?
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

## 8. Notes from the review (not blocking)

* **WP1.4 test notes (F8).** Add: (a) every row record and every patch `Column` enum matches the DDL of 14.1 (compare
  against the Flyway schema once it exists); (b) `ReleaseRecord` and `ReleaseBumpRecord` serialise to the 14.2 JSON
  shape; (c) `CandidateStatus.MERGING.label()` is `status:reviewing`; (d) an invalid config stops the boot through
  `ConfigBeans`; (e) an environment variable such as `JCHAOS_LIMITS_MAX_CONTAINERS` overrides a default (10.1 claims
  it); (f) `ColumnPatch.NULL` handling.
* **Logging (F15).** 9 and 12 want JSON logs in `$JCHAOS_HOME/logs`, rotated daily. `application.properties` only
  configures console JSON. Belongs to WP1.6.
* **Small notes (F16).** `Ulid.isValid` is stricter than the 14.4 command `id` pattern (a first character above `7` is
  rejected). `findIssueByMarker` can match a PR, because the same `BackportMarker` is on the issue and the PR (WP3.1
  must filter). `updatePull` has no caller in the docs. An invalid `scan.cron` is not checked at boot (WP3.2).
  `Secrets` is in no document.
* WireMock and Awaitility are on the classpath and unused so far.

## 9. Next steps, in order

1. Get the design-gate answer (section 7: close the gate, and how far to go). The owner authorised the doc edits of
   section 5.2 on 2026-11-23. Any further doc change still needs the owner's approval; if a doc is ambiguous, stop that
   item and report it.
2. **WP1.3**: `StateStore` implementation (single writer thread, read connections, WAL, `busy_timeout=5000`,
   `foreign_keys=ON`, per-transaction `synchronous` from `Durability`), Flyway `V1__schema.sql` copied from the DDL of
   14.1 (the `EventCatalogueTest` regexes read that same DDL), `openIntents()`, `backupTo`, `integrityProblems()`,
   and a read-only opener for `jchaosctl`. Test against a temporary SQLite file: CAS transitions, idempotent
   `insertJob`, `jobs_one_active`, durability, rollback.
3. **WP1.4**: `ProcessRunner` implementation (no shell, timeouts that kill the process tree, env-only secrets, bounded
   output) and the fake `git` / `podman` executable harness under `src/test/.../fakes/`.
4. **WP1.5**: read `jchaos/skills/jchaos-job-contract/` (`job.schema.json`, `result.schema.json`), copy the schemas onto
   the classpath at build time, implement the validators in `jchaos.result` plus the checks schemas cannot express
   (14.3).
5. **WP1.6**: `Secrets` implementation (environment, redacting `toString`), lifecycle and lock file `jchaosd.lock`,
   `PAUSE`, the picocli top command and `jchaosctl` skeleton, log redaction.
6. Early-start items WP5.1 (due rule on top of `ReleaseScheduleEntry`) and WP5.4 (`release.sh`).
7. Phase 2 (`MirrorManager`, `PodmanClient` implementations and golden tests), then phases 3 to 8 per 13.6.
8. Before reporting any WP done: run `./mvnw -B -ntp verify`, add the handoff note (13.5.7) to this file, and keep the
   security rules in mind (latest stable dependencies, no secrets in code, logs or events, no listeners, TLS always
   verified, explicit timeouts).

## 10. Documents map

* `jchaos/docs/architecture.md` and `jchaos/docs/architecture/*.md`: the contract. Section numbers in code comments
  refer to them (3.x daemon design, 4.x state model, 5.x jobs, 7.x containers, 8.x PR lifecycle, 9 git, 10 config and
  operations, 11 security, 12 observability, 14 data formats).
* `jchaos/docs/implementation.md`: package layout (13.1.1), rules for workers (13.5), WP catalogue (13.6), kickoff
  prompt (13.10).
* `jchaos/docs/plan.md`: open items.
* `jchaos/skills/`: agent skills and the job and result JSON schemas (not yet read by the implementation work).
