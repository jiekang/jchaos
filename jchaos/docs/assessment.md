# jchaos architecture assessment

Date: 2026-12-22. Branch `jchaos`, working tree as it stood (the CI assessment/waiver feature is uncommitted).

This document compares the architecture documents (`docs/architecture.md`, `docs/architecture/*.md`, `docs/implementation.md`, `docs/test-review.implementation.md`, `docs/runbook.md`) with the implementation (`daemon/`, `skills/`, `docker/`, `scripts/`, `proxy/`, `systemd/`). It lists where they deviate, what the docs promise that does not exist, what exists that the docs do not mention, and which side is more plausibly the one to fix.

## 1. Method

The assessment was split into five read-only reviews, one per area, run as separate subtasks. Each reviewer extracted the checkable claims of its documents (config keys, DDL, event types, triggers, gates, podman flags, and so on), located the code for each, and classified it as aligned, deviation, missing, undocumented or stale doc. Finding IDs `P<part>-<n>` identify the review part.

| Part | Documents | Code |
|------|-----------|------|
| 1 | architecture 1/2, daemon-design, configuration-and-operations, observability, runbook | `cli`, `config`, `recovery`, `ops`, resources, systemd |
| 2 | state-model, data-formats | `store`, `model`, `result`, migrations, schemas, `publish`, `LedgerWatcher` (state parts) |
| 3 | jobs-and-scheduling, daily-scan | `watch`, `dispatch`, `scan`, `release` |
| 4 | pull-request-lifecycle, test-review.implementation | `pr`, `gate`, `github`, CI classes, CI skill |
| 5 | agent-containers, workspaces-and-git, security-model, implementation (assets) | `podman`, `git`, `supervisor`, `docker`, `scripts`, `proxy`, `skills`, `systemd` |

Verification done: reading source, grep, and, for part 4, running the unit tests of the gate/PR/CI classes (`MergeTrainTest`, `CiEvidenceServiceTest`, `ResultProcessorTest`, `JanitorTest`, `T15CiAssessTriggerTest`, `CiJobNamesTest`, `CiAssessPipelineTest`: all pass). The daemon was not started, no container was run, `-Pe2e` tests were not run, and `/var/jchaos` was not readable. The consolidating author re-checked in source the findings P1-01, P3-01, P3-02, P3-03, P4-01 and P4-04 and confirmed them.

## 2. Verdict

The design and the implementation are closely aligned in their static contract and in most of the dynamic behaviour. Config keys and defaults, the SQLite DDL and migrations, `job.json`/`result.json` schemas, labels and markers, the trigger table T1 to T15, dispatch rules, the Merge Gate G1 to G5 and waiver conditions W1 to W6, the ref allowlist, the container isolation flags, the egress proxy, intake/harvest checks and the systemd units all match the documents. The CI assessment/waiver feature (CA.1 to CA.7 of `test-review.implementation.md`) is functionally complete.

The deviations cluster in four places:

1. **Failure paths that end nowhere.** A job that exhausts its attempts never fails its candidate (P4-01), and a `CANNOT_BACKPORT` fix with prerequisites leaves the candidate permanently stuck (P3-01). The janitor does not do what section 8.4 says (P3-04, P4-06). Release CI that never starts waits for ever (P3-02).
2. **Event emission.** 18 of the 60 catalogued event types are never written (P2-01 to P2-03). Two alert rules and several daily-report counters depend on them and cannot work.
3. **Operator surface.** `jchaosctl release-verify` and `jchaosctl jobs` do not exist (P1-01, P1-02), and the documented recovery for a failed release is therefore impossible.
4. **Stale documentation.** About a third of the findings are the doc being out of date; for those the doc is the thing to fix.

### Scorecard

| Part | High | Medium | Low | Total |
|------|-----:|-------:|----:|------:|
| 1 Daemon, config, ops | 2 | 5 | 12 | 19 |
| 2 State model, data formats | 1 | 8 | 14 | 23 |
| 3 Jobs, scan, release | 1 | 3 | 4 | 8 |
| 4 PR lifecycle, gate, CI waiver | 1 | 5 | 9 | 15 |
| 5 Containers, git, security | 0 | 0 | 4 | 4 |
| **Total** | **5** | **21** | **43** | **69** |

Some findings overlap and are counted once per part: P3-04 and P4-06 (janitor), P2-09 and P4-12 (`ci_runs.base_sha`), P1-01 and P2-03 (`release-verify`).

## 3. Priorities

### 3.1 Fix in code first (High)

| ID | Problem | Consequence |
|----|---------|-------------|
| P4-01 | A `FAILED` job (attempts exhausted) is never mapped to its candidate. | Candidate stays `DISCOVERED`/`AUTHORING`/`FIXING`/`REVIEWING` for ever; for a PR it can block the merge train (P4-02). |
| P3-01 | `fix` with `CANNOT_BACKPORT` and prerequisites closes the PR but keeps `branch`/`pr_number`, and does not delete the branch (`pr/ResultProcessor.java:463-493`). | After the prerequisites merge, `T2AuthorTrigger` sees the old branch/PR and never creates an `author` job. |
| P1-01 | `release-verify` is not in the CLI and `CommandConsumer.java:199` rejects it. `ReleaseOrchestrator.handleReleaseVerifyCommand` exists, is tested, and is never called. | A `verification_failed` release cannot be repaired as the docs describe. |
| P1-02 | `jchaosctl jobs` does not exist. | Documented read-only queue listing is unavailable. |
| P2-01 | `container_crash` and `verification_failed` events are never written. | The "repeated OOM" and "release verification failed" alerts can never fire. |

### 3.2 Fix next (Medium, behaviour)

| ID | Problem |
|----|---------|
| P4-02 | Merge train queue is not filtered by G1: an unapproved PR at the head blocks the train and may be `update-branch`ed before approval. |
| P4-03 | A version-bump PR waiting for CI does not hold the train; backport PRs keep merging and can starve it. |
| P4-04 | G1 carry-over for merge commits also accepts a second parent that descends from master (`gate/MergeGate.java:191-196`), so unreviewed code can inherit an approval. Security-relevant. |
| P4-05 | T14 measures push time from `candidates.updated_at`, which any write resets; the T14 retrigger lacks the recorded-intent guard. |
| P3-02 | Release verification: the "CI never started" branch is an empty stub (`release/ReleaseOrchestrator.java:255-261`). |
| P3-03 | Release tag message lists every merged backport ever, not the delta since the previous release (`collectMergedBackportsSince` ignores its arguments). |
| P3-04, P4-06 | Janitor ignores `policy.stale-pr-days`, never closes with a reason comment, only resumes `PR_OPEN`, and does not run after the daily scan. |
| P2-05 | Issue watermark and ETag advance before the rest of the watch cycle commits. |
| P2-08 | Watch cycle re-polls CI for every open PR every 60 s and does no review fetch; the documented request budget does not hold. |
| P1-03 | Token-scope and clock-skew checks make an unreachable GitHub fatal at startup, contradicting the outage-survival goal. |
| P1-04, P1-05 | No heartbeat doctor check or alert; MDC log fields are documented and never set. |

### 3.3 Fix in the docs

Items where the code is more plausibly right: P2-06 ("the watcher never writes to GitHub" is false), P2-07 (undocumented `upstream_jdk_tip`/`last_scan_at`/`last_heartbeat_at` sync keys; or fix code, see table), P1-07, P1-08 to P1-11, P1-14, P1-19, P3-06 to P3-08, P4-07 to P4-09, P4-14, P5-01 to P5-04, and the smaller P2 items (P2-16, P2-19, P2-20, P2-22). Details in section 4.

## 4. Findings by area

Type: **D** deviation, **M** missing implementation, **U** undocumented behaviour, **S** stale doc. "Fix" names the side that should change: *code*, *doc*, or *decide*.

### 4.1 Daemon, config, operations, observability (Part 1)

Aligned: all config keys/defaults and cross-field validation, process model, single-instance lock, boot-id, recovery order, shutdown drain, PAUSE file and label kill switches, command-file protocol, backups, log retention, alert rules (consumer side), daily report, ref allowlist, stage-mode enforcement, systemd unit, runbook wording of doctor messages.

| ID | Sev | Type | Finding | Fix |
|----|-----|------|---------|-----|
| P1-01 | High | M | `jchaosctl release-verify` not wired (`cli/JchaosCommand.java:23-31`, `ops/CommandConsumer.java:199`); orchestrator method unused. | code. **Resolved**: `cli/ReleaseVerifyCommand` is registered and `CommandConsumer` calls `handleReleaseVerifyCommand`. |
| P1-02 | High | M | `jchaosctl jobs` missing; `status` shows no queue. | code (or drop from doc). **Resolved**: `cli/JobsCommand.java` and `JobsReport` list running, queued and the 10 most recent finished jobs, read-only (`JobsReportTest`, `JchaosctlTest`). |
| P1-03 | Med | D | `TokenScopesCheck`/`ClockSkewCheck` fail startup when GitHub is unreachable or rate limited (`ops/DaemonLifecycle.java:81,120-122`); doc also still says they "do not run". | code, then doc. **Resolved**: both checks report `SKIPPED` when GitHub is unreachable or rate limited; startup logs a warning and goes on. A bad scope or a skew above 300 s is still fatal. Documented in `configuration-and-operations.md` 10.2. |
| P1-04 | Med | D | `last_watch_ok` only printed by `status`; no doctor check and no stalled-watcher alert. | code or doc |
| P1-05 | Med | M | MDC fields `job_id`, `bug_id`, `kind`, `event` documented, never set. | code or doc |
| P1-06 | Med | M | `doctor` has no host-sizing check (16 cores, 32 GB, 250 GB). | doc (advisory) or WARN check |
| P1-07 | Med | D | DB integrity check/move-aside runs before the store opens, not as recovery step 2; net effect safe. | doc |
| P1-08 | Low | S | Daemon is started from the Picocli entry point, not a `StartupEvent` handler. | doc |
| P1-09 | Low | S | GitHub access uses JDK `HttpClient`, not `quarkus-rest-client`. | doc |
| P1-10 | Low | S | `@RunOnVirtualThread` not used anywhere; virtual-threads flag set but unused. | doc |
| P1-11 | Low | S | `quarkus.http.host-enabled=false` in daemon-design/security-model vs "not set" in 10.1; code matches 10.1. | doc |
| P1-12 | Low | U | `DiskGuard` (5 m) and `BackupService` (1 h) ticks not listed in 3.1.1. | doc |
| P1-13 | Low | U | Catch-up scan also runs at runtime via `ScanRetryScheduler`; startup catch-up blocks the main thread. | doc, consider async |
| P1-14 | Low | D | Job with a recorded `container_id` and missing container is `LOST` even if the lease has not expired. | doc |
| P1-15 | Low | M | `mode_changed` never emitted; release-branch-conflict alert only during recovery. | code or doc |
| P1-16 | Low | D | `status` does not show rejected commands. | code or doc |
| P1-17 | Low | D | `LogRetention` may not prune an index-less rotated file name; unconfirmed on a live host. | verify, then code |
| P1-18 | Low | D | "Job LOST twice" rule checks `attempt >= 2` on a transient state; rarely fires. | code (count `job_lost` events) |
| P1-19 | Low | S | `JchaosConfig` Javadoc says scan cron is host-local time; behaviour is UTC. | comment |

Also noted: the unit file adds `jchaos-proxy.service`, which 10.2 does not mention; `ci waiver` and `credentials` doctor checks are undocumented; `stage.sh`, `step5.sh`, `step6.sh` are untracked acceptance helpers with hard-coded values and must not be committed as they are; the two `ci-assess` reconciliation rows in 3.4.4 have no dedicated `ReconcileRow`.

### 4.2 State model and data formats (Part 2)

Aligned: V1 DDL equals the doc DDL, V2 migration, pragmas and durability, enums, label vocabulary, markers, `sync_state` constants, `job.schema.json`/`result.schema.json` (including all `ci-assess` rules), command-file format, the 60 event names (`EventCatalogueTest`).

| ID | Sev | Type | Finding | Fix |
|----|-----|------|---------|-----|
| P2-01 | High | M | `container_crash`, `verification_failed` never emitted; `AlertEngine` reads them. | code |
| P2-02 | Med | M | `pr_opened`, `pr_closed`, `ci_retrigger`, `release_tagged`, `release_verifying`, `release_bump_opened` never emitted; daily report counters always 0 (facts are written as `status_changed`). | code or change report |
| P2-03 | Med | M | Ten more catalogued types never emitted (`mode_changed`, `prerequisite_unresolved`, `branch_pushed`, `ci_run_observed`, `gate_evaluated`, `branch_updated`, `janitor`, `release_missed`, `release_branch_cut`, `release_verified`). 18 of 60 in total. | decide per type |
| P2-04 | Med | D | No `status_changed` at `Janitor.java:89,127`, `MergeTrain.java:263`; no `job_queued` at four `insertJob` sites. | code (emit in `SqliteWriter`) |
| P2-05 | Med | D | Watermark/ETag stored before the cycle completes (`LedgerWatcher.java:303-320`). | code |
| P2-06 | Med | S | "The watcher never writes to GitHub" is false; it reverts labels, mirrors pause state, and drives the production PR lifecycle. | doc |
| P2-07 | Med | D | Scan reads `upstream_jdk_tip`; documented `upstream_tip` is write-only; `last_scan_at`, `last_heartbeat_at` undocumented. | code (preferred) or doc |
| P2-08 | Med | D | CI polled unconditionally per open PR each cycle; no review fetch (`LedgerWatcher.java:615-633`, `gate/CiTracker.java:56-65`). | code or doc |
| P2-09 | Med | D | `ci_runs.base_sha` never populated; `ci-run.json` gets `null`. | code |
| P2-10 | Low | M | `ci_runs.status = not_started` never written. | doc and drop constant |
| P2-11 | Low | M | `daily_stats` token/cost/turn columns never written (`addUsage` has no caller). | code or doc |
| P2-12 | Low | D | `detail_json` minimums not met by several events; ints vs strings vary. | code |
| P2-13 | Low | M | `paused`/`resumed` sources `file`, `bob_outage` never emitted. | code or doc |
| P2-14 | Low | D | `command_rejected` records the raw file name and unknown command text. | doc |
| P2-15 | Low | D | Removing the `backport` label from a candidate issue hides it from the watcher; nothing restores it. | code or doc |
| P2-16 | Low | U | PRs also carry `cpu-security`; PR labels repaired only while in flight. | doc |
| P2-17 | Low | D | "Never trusts a cached copy of human intent": dispatch uses the pause state of the last watch cycle. | doc |
| P2-18 | Low | M | Rate-limit window is not remembered; every tick retries. | code or doc |
| P2-19 | Low | U | `[stage]` title prefix, separate report issue when no summary exists, no report on first start. | doc |
| P2-20 | Low | S | `ResultChecker` Javadoc stale; daemon-added review `head_sha` undocumented. | doc/Javadoc |
| P2-21 | Low | U | `alert_raised` is also used by the scan as an internal signal. | doc or new type |
| P2-22 | Low | S | Small gaps: `intent_done` pairing field, `fix` `job.json` fields, required `failures[].note`, `jobs.created_at`. | doc |
| P2-23 | Low | D | A GitHub outage also stalls local-only watch steps (triage and result processing). | doc or reorder |

### 4.3 Jobs, triggers, scan, release (Part 3)

Aligned: job kinds, T1 to T15 (except as noted), dispatch rules 1 to 6, backoff and attempts, open-PR ceiling, prerequisite graph (depth, cycles, auto-discovery, cascading failure, promotion), daily scan ingestion and force-push fallback, security classification, summary publication, release schedule and `missed` tracking, version-bump PR flow.

| ID | Sev | Type | Finding | Fix |
|----|-----|------|---------|-----|
| P3-01 | High | D | `CANNOT_BACKPORT` with prerequisites: PR closed, branch not deleted, `branch`/`pr_number` not cleared; author is never retriggered (`pr/ResultProcessor.java:463-493`, `watch/triggers/T2AuthorTrigger.java:42-44`). | code |
| P3-02 | Med | M | Release CI start-timeout check is a comment stub (`release/ReleaseOrchestrator.java:255-261`); verification can wait for ever. | code |
| P3-03 | Med | D | Tag message lists all merged backports (`ReleaseOrchestrator.java:475-484`), not the delta, and has no "first 50, and N more" cut. | code |
| P3-04 | Med | M | `policy.stale-pr-days` never evaluated; janitor not run after the scan (see P4-06). | code |
| P3-05 | Low | M | No check that the release branch tip still equals `base_sha` before tagging; no alert or tag-message note. | code |
| P3-06 | Low | S | `T11ApproveTrigger` is never invoked; G1 logic lives in `MergeGate`. | code (delete or use) |
| P3-07 | Low | S | `DispatchRules.PRIORITY` comment says `release` is not in the doc; it is. | comment |
| P3-08 | Low | S | T15 fingerprint uses `:` separators; doc shows plain concatenation. | doc |

### 4.4 PR lifecycle, merge gate, CI waiver (Part 4)

Aligned: PR opening (branch name, title, body, marker), ref allowlist, review submission, G1 to G5, squash message and `sha` guard, update-branch, merge train ordering, CI job classification, T8/T14/T15, waiver W1 to W6 with its grant order, skills, and CA.1 to CA.7.

| ID | Sev | Type | Finding | Fix |
|----|-----|------|---------|-----|
| P4-01 | High | M | Exhausted `triage`/`author`/`fix` job never sets the candidate `failed` (`supervisor/ContainerSupervisor.java:954-962`). `review` exhaustion is unspecified. | code, and doc for `review`. **Resolved**: `ContainerSupervisor.failCandidate`. Decision for `review`: the candidate stays `reviewing` (no failure); documented in `jobs-and-scheduling.md` 5.3 and `pull-request-lifecycle.md` 8.4. |
| P4-02 | Med | D | Train queue not filtered by G1 (`gate/train/MergeTrain.java:194-209`): head-of-line blocking, early `update-branch`. | code |
| P4-03 | Med | D | Version-bump PR waiting for CI does not hold the train (`MergeTrain.java:82-86`). | code |
| P4-04 | Med | D | G1 carry-over accepts a second parent that descends from master (`MergeGate.java:191-196`). | code (security) |
| P4-05 | Med | D | T14 clock uses `candidate.updatedAt()` (`LedgerWatcher.java:812-822`); no recorded-intent guard on the retrigger. | code |
| P4-06 | Med | D/M | Janitor does far less than 8.4 (`pr/Janitor.java:62-131`): no stale rule, no close-with-reason, no `REVIEWING`/`FIXING` resume, no orphan `backport/*` PRs. | code or narrow doc |
| P4-07 | Low | D | A further `CI_UNRELATED` closes the PR in code (`ResultProcessor.java:436-438`) but is an invalid result in `ResultChecker`; the doc says "treated like a related failure". | doc, remove dead branch |
| P4-08 | Low | S | `MERGING` is never entered. | doc or code |
| P4-09 | Low | S | `FIXING --> CLOSED: CANNOT_BACKPORT` in 8.1; code sets `FAILED`. | doc |
| P4-10 | Low | U | Branches of closed or failed PRs are never deleted. | decide, document. **Resolved (decision: keep)**: branches are deleted only after a merge or when a `CANNOT_BACKPORT` with prerequisites blocks the candidate; others are kept for diagnosis. Documented in `pull-request-lifecycle.md` 8.4 ("Branch retention"). |
| P4-11 | Low | D | PR title is not sanitised; `Templates.backportPrTitle` exists unused. | code. **Resolved**: `ResultProcessor` builds the title with `Templates.backportPrTitle` (`ResultProcessorTest`). |
| P4-12 | Low | D | `CiTracker` skips ETags and re-downloads failure logs each cycle into an unread cache; T8 log cap differs from 200 KiB. | code |
| P4-13 | Low | U | G3/G4 mean "no test job failed"; T8 can queue a `fix` for a run that passes G3/G4. | doc and T8 |
| P4-14 | Low | S | `test-review.implementation.md` has no status markers; CA.8 scenarios live in `src/test/.../prod`, not `src/e2e/prod`. | doc |
| P4-15 | Low | U | Review and waiver processing repeats idempotent GitHub calls each 60 s cycle. | code |

CI assessment plan status (from the review): CA.1 to CA.7 done, CA.8 partial (scenarios (a) to (k) exist as in-process tests in `CiAssessPipelineTest`; the e2e class covers only c3a-d, c4, c8), acceptance criteria 1 to 9 covered by named tests.

### 4.5 Containers, git, security, agent assets (Part 5)

Aligned: all `podman run` hardening flags and mounts, secret handling in `inspect.json`/stderr, the egress proxy (CONNECT-only, global-IP check, wildcard rules), hardened `GitCommand`, reference-clone workspaces, intake/harvest verification (bundle size, `head_sha`, ancestry, forbidden paths, symlinks/submodules, identity, credential scan, mirror ref under lock), failure classification, retention and sweeps, safe deletion, scripts, skills, prompts, systemd units. The section 8.2 intake checks that part 4 left open were verified here.

| ID | Sev | Type | Finding | Fix |
|----|-----|------|---------|-----|
| P5-01 | Low | S | 7.1 says UBI minimal; `Dockerfile.agent` and 7.2.3 use `fedora-minimal`; `build-agent-image.sh` header comment is stale. | doc |
| P5-02 | Low | S | 7.1 omits `ccache.tar.xz` from the operator inputs. | doc |
| P5-03 | Low | S | Section 9 describes `git worktree`; code uses reference clones with alternates (as 9.2 says). | doc |
| P5-04 | Low | S | 7.1/13.2 give a bare `podman build`, which fails without `BOB_VERSION`; use `scripts/build-agent-image.sh`. | doc |

Caveat: this part reports no Medium or High findings. It is the area with the least runtime evidence (no container was run), so treat it as "static contract matches", not as a security sign-off.

## 5. Missing implementations (consolidated)

Documented but absent: `jchaosctl release-verify` and its wiring (P1-01); `jchaosctl jobs` (P1-02, now implemented); candidate `failed` on job exhaustion (P4-01, now implemented); stale-PR closure and the janitor's documented duties (P3-04, P4-06); release CI start-timeout (P3-02); release-branch tip check before tagging (P3-05); MDC log fields (P1-05); doctor heartbeat check and stalled-watcher alert (P1-04); host sizing check (P1-06); 18 catalogued events (P2-01 to P2-03); `daily_stats` usage columns (P2-11); `ci_runs.base_sha` (P2-09); `paused`/`resumed` sources `file` and `bob_outage` (P2-13); the rate-limit skip window (P2-18); the `MERGING` state transition (P4-08).

## 6. Undocumented behaviour (consolidated)

`DiskGuard` and `BackupService` ticks (P1-12); runtime catch-up scan (P1-13); extra doctor checks `ci waiver` and `credentials`; the proxy unit dependency in `jchaosd.service`; `upstream_jdk_tip`, `last_scan_at`, `last_heartbeat_at` sync keys (P2-07); PR `cpu-security` label (P2-16); `[stage]` title prefix and separate report issue (P2-19); `alert_raised` as a scan signal (P2-21); daemon-added review `head_sha` (P2-20); no branch deletion on closed/failed PRs (P4-10, now documented); G3/G4 semantics (P4-13).

## 7. Suggested order of work

1. Close the dead-end failure paths: P4-01, P3-01, then P4-02/P4-03 (they interact: a stuck PR blocks the train).
2. Fix the security-relevant G1 carry-over (P4-04).
3. Wire `release-verify` and fix the release verification gaps together (P1-01, P3-02, P3-03, P3-05, P2-01 for `verification_failed`).
4. Make event emission match the catalogue in one pass (P2-01 to P2-04, P1-15, P2-13). Prefer emitting `status_changed` from `SqliteWriter.updateCandidate` and adding a test that every catalogued type is emitted or marked reserved.
5. Janitor and stale PRs (P3-04, P4-06), T14 clock (P4-05), watermark ordering (P2-05), CI polling cost (P2-08, P4-12, P2-09).
6. One documentation pass for the "fix doc" items in section 3.3, including a status line for each work package in `test-review.implementation.md`.
7. Decide, then document: `jobs` command (or drop it), branch deletion policy (P4-10), `review` exhaustion (P4-01), startup behaviour with GitHub unreachable (P1-03). **Done**: `jobs` is implemented (P1-02), branches of closed or failed PRs are kept (P4-10), `review` exhaustion leaves the candidate `reviewing` (P4-01), and an unreachable GitHub skips the token-scope and clock checks at startup (P1-03).

## 8. Limits of this assessment

- Findings come from reading source and docs, plus the unit tests named in section 1. Nothing was run end to end; container, Podman, live GitHub, Quarkus scheduler and live log-rotation behaviour are untested.
- Part 5 found only Low items; its coverage rests on static review and golden tests.
- Part 1 initially judged two alert rules aligned from the consuming side; part 2 showed the emitting side is missing (P2-01). Similar "consumer exists, producer missing" gaps may exist elsewhere.
- Event emission was determined by searching for `EventTypes.<NAME>` in event construction; a dynamic construction would have been missed.
- The working tree contains uncommitted CI-assessment work; findings may shift once it is committed.

## 9. Resolution status

Items closed in the working tree after this assessment was written: P1-01, P1-02, P1-03, P4-01 (code for `triage`/`author`/`fix`, decision for `review`), P4-10 (decision: keep the branches) and P4-11. P3-01 is also fixed in code: `ResultProcessor.handleCannotBackport` deletes the branch and clears `branch` and `pr_number` when the candidate becomes `blocked`. All other findings in section 4 are **open** and were not re-verified here; the "Fix" column still names the side that should change.
