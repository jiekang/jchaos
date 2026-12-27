# jchaos performance review and plan

Scope: `daemon/src/main/java/jchaos` (store, watcher, publication loop, supervisor, dispatcher, merge gate, git mirror, GitHub gateway).

Method: static code review only. Nothing was profiled or benchmarked, so every "cost" below is derived from reading the code and the default intervals (`watch.interval` = 60s, `supervisor.interval` = 5s, see `docs/architecture/configuration-and-operations.md`). Before implementing a fix, measure it. Section 6 lists what to measure.

## How the daemon spends time

| Loop | Period | Thread model | Main costs |
|---|---|---|---|
| `LedgerWatcher.tick` | 60s | one `synchronized` pass | GitHub REST calls (sequential, blocking), git subprocesses, SQLite reads and writes |
| `PublicationLoop.tick` | 60s | one `synchronized` pass | per-candidate signature, GitHub writes |
| `ContainerSupervisor.tick` + `Dispatcher.dispatch` | 5s | `synchronized` on the supervisor | SQLite scans, `podman inspect`, git worktree creation |

Ticks skip themselves while the previous one runs (`ConcurrentExecution.SKIP`), so a slow pass shows up as lost cadence, not as parallel work. All GitHub traffic is serial and paced, and all git mutations share one `MirrorLock`.

Findings are ordered by expected impact. Severity reflects growth with ledger size or open-PR count, not constant overhead.

---

## 1. High impact

### H1. Every launch fetches origin while holding the supervisor monitor and the mirror lock

- `GitMirrorManager.createWorktree` (`git/GitMirrorManager.java:479-481`) calls `fetchOrigin()` first.
- `fetchOrigin` (`:169-182`) runs two `git fetch` processes (heads with `--prune`, then tags) under `MirrorLock`, with `FETCH_TIMEOUT`.
- `ContainerSupervisor.launch` (`supervisor/ContainerSupervisor.java:206`) is `synchronized`, and so is `tick()` (`:471`).

Effects:
- Launching N jobs in one dispatch costs 2N network fetches, even though the mirror was fresh a moment earlier.
- While a fetch runs, `tick()` cannot renew leases. The lease is 6 supervisor intervals (about 30s), so a slow fetch can make healthy RUNNING jobs look expired.
- Anything that needs the mirror lock waits, for example `checkCleanMerge` from the watcher and merge train.
- The checkout that follows (`:489`) writes a full JDK working tree per job.

Fixes:
1. Coalesce fetches: remember the time of the last successful `fetchOrigin` and skip a new one if it is younger than a small TTL (for example 30-60s), unless the requested base is a `Detached` SHA missing from the mirror.
2. Fetch heads and tags in one `git fetch` invocation with both refspecs. That halves the process count and round trips. The no-overwrite behaviour for tags must be preserved, so check that git still refuses to move a tag in a combined fetch.
3. Move the fetch out of `launch`: have the dispatcher refresh the mirror once per dispatch pass, before launching any job, outside the supervisor monitor.
4. Consider making the working tree cheaper (`git worktree` with sparse checkout, or a reflink copy of a prepared tree). Measure the checkout time first; this is only worth it if it dominates.

### H2. Supervisor tick loads every succeeded and failed job, forever

**Status: fixed.** Migration `V3__job_sweep.sql` adds `jobs.swept_at` and two partial indexes. The sweeps read only `FinishedJob` rows through `failedJobsToSweep` / `succeededJobsToSweep` (retention filtered in SQL), run at most once per `ContainerSupervisor.JOB_SWEEP_EVERY` (1 minute), and a swept job is never visited again. The index idea for plan item 4 uses the real uppercase state names. The perf-index migration for M3/M4 therefore becomes `V4`.

The original finding follows.

- `tick()` (`supervisor/ContainerSupervisor.java:478-486`) calls `store.jobsByState` for `LOST/INTERRUPTED`, `FAILED` and `SUCCEEDED` every 5s.
- `jobsByState` (`store/SqlReader.java:100-108`) is `SELECT * FROM jobs WHERE state IN (...)`. That includes `result_json`, which can be large (findings, summaries, logs tail).
- Jobs are never deleted (the only `DELETE FROM` statements are for prerequisites and sync state).
- `sweepSucceeded` (`:616-625`) does `Files.exists` per old job on every tick, even long after the work is done.

Cost grows linearly with the total number of jobs ever run, every 5s: row decoding, blob reads, object allocation, and a stat call per finished job.

Fixes:
1. Do not fetch the whole row for sweeps. Add a narrow query that returns only `job_id, bug_id, kind, finished_at, worktree_path` for rows that still need work.
2. Make the sweeps selective in SQL: for `SUCCEEDED`, only rows with `finished_at < now - retention.job_logs` and a marker that the job directory still exists; for `FAILED`, only rows with `worktree_path IS NOT NULL`. Record the cleanup in the row (for example clear `worktree_path`, or add a `swept_at` column) so a swept job is never visited again.
3. Run the retention sweeps on a slower cadence (for example once a minute) instead of every 5s. Lease renewal and reaping need the 5s cadence; the sweeps do not.
4. Add a partial index to support it, for example `CREATE INDEX jobs_sweep ON jobs (state, finished_at) WHERE state IN ('succeeded','failed')`. Check the actual state wire names in `JobState` first.

### H3. GitHub call fan-out per open PR per 60s cycle

**Status: fixed.** `DefaultGitHubGateway` now supports conditional ETag caching and 304 handling with write invalidation for `pull(n)`, `issue(n)`, and `remoteBranch(b)`. `LedgerWatcher` builds per-cycle branch and PR snapshots (`openBackportPulls` and `remoteBranches(prefix)`) and caches issue snapshots across cycles, passing snapshots through to `pollCiForOpenPrs`, `evaluateCiTimeouts`, and `MergeTrain`.

The original finding follows.

For each open candidate PR, one watcher cycle makes these calls (`watch/LedgerWatcher.java`, `gate/train/MergeTrain.java`, `gate/CiTracker.java`):

| Where | Call |
|---|---|
| `pollCiForOpenPrs` `:734` | `gateway.remoteBranch(branch)` |
| `CiTracker.pollCi` `:81` | `workflowRuns(headSha, etag)` (conditional, cheap when unchanged) |
| `pollCiForOpenPrs` `:744` | `gateway.pull(prNumber)` |
| `evaluateCiTimeouts` `:936` | `gateway.issue(issueNumber)` |
| `evaluateCiTimeouts` `:945` | `gateway.pull(prNumber)` (same PR again) |
| `evaluateCiTimeouts` `:953` | `gateway.remoteBranch(branch)` (same branch again) |
| `MergeTrain.isG1Approved` `:117` | `gateway.remoteBranch(branch)` (again, per train candidate until one is approved) |
| `MergeTrain.processTrainCandidate` `:259` | `gateway.remoteBranch(branch)` (again) |

That is about 6 to 8 GETs per PR per minute, most of them for the same data within one cycle. They are blocking and serial, so wall time grows with `open PRs * request latency`. Unconditional requests also count against the rate limit.

The gateway already exposes the batch shapes needed: `openBackportPulls` (all open PRs with head SHA and labels, with an ETag in `processPulls` at `:406`) and `remoteBranches(prefix)`.

Fixes:
1. Build a per-cycle snapshot once at the top of `tick()`: `Map<branch, headSha>` from one `remoteBranches(prefix)` call, and `Map<prNumber, PullSnapshot>` from the `openBackportPulls` result already fetched in `processPulls`. Pass it to `pollCiForOpenPrs`, `evaluateCiTimeouts` and `MergeTrain`. Fall back to the single-item call only for a candidate that is missing from the snapshot.
2. Replace the per-PR `gateway.issue(n)` in `evaluateCiTimeouts` with the issue list already fetched by `processIssues`, or add a cheap cache keyed by issue number and invalidated by that list's ETag/watermark.
3. Add ETag support to `pull(n)`, `issue(n)` and `remoteBranch(b)` for the cases that remain (store the ETag per URL in `sync_state` or in memory). A 304 does not count against the primary rate limit.

Verified: `backportIssues` sends the conditional request with a `since` query parameter that moves every cycle (`ISSUES_WATERMARK`). GitHub's ETag generation accommodates the moving `since` parameter when no issues are updated (returning `304 Not Modified`), so conditional caching works as intended and does not waste rate limit.

### H4. Merge-gate and git subprocess repetition per PR per cycle

- `MergeGate.evaluateG1` (`gate/MergeGate.java:171`) is called at `LedgerWatcher:745`, `LedgerWatcher:790`, `MergeTrain:118`, `MergeTrain:289` and elsewhere, for the same candidate and head in the same cycle.
- Each call re-reads the latest REVIEW job (including `result_json`), re-parses it with Jackson, and on the carry-over path runs up to 5 git subprocesses (`exists` x2, `parents`, `isEmptyCommit` which itself runs `rev-list` and `rev-parse`, `resolve`, `isAncestor`).
- `MergeGate.evaluate` runs G2 and G5 which add `merge-base --is-ancestor` and `merge-tree` per evaluation.
- Each subprocess is a fork+exec plus three virtual threads and an environment copy (`git/DefaultProcessRunner.java:47-97`).

Fixes:
1. Memoise `evaluateG1` per `(bugId, headSha, latestReviewJobId)` for the duration of one watcher cycle, or longer with a small bounded cache: the inputs are immutable once a REVIEW job is SUCCEEDED and a head SHA is fixed. Only the "origin base moved" branch depends on mutable state, so include the origin base SHA in the key.
2. Cache the pure git facts that are keyed by SHA and never change: `parents(sha)`, `isEmptyCommit(sha)`, `exists(sha)` when true. Bound the cache (for example 1,000 entries).
3. Where several git facts are needed for one SHA, use one `git cat-file --batch` / `git rev-list --parents -n 1` call rather than 3-5 separate processes. A long-lived `git cat-file --batch-check` process would remove most fork cost for `exists` and `resolve`, at the price of lifecycle handling (restart after mirror repair/fetch).
4. Do not run `evaluate` (G2, G5) on a PR whose head and base SHA have not changed since the last evaluation. `recordEvaluation` already dedupes the event, but the git work still runs first.

---

## 2. Medium impact

### M1. Publication loop is O(all candidates ever) every 60s

`PublicationLoop.publishCandidates` (`publish/PublicationLoop.java:187-204`) iterates all candidates in every status, including terminal ones. For each, it builds the full title and body (`Templates.candidateIssueBody`), computes labels, sorts them, hashes with SHA-256, and runs a `sync_state` query, only to find that nothing changed. `MessageDigest.getInstance` is also called per candidate.

Fixes:
1. Skip candidates that cannot have changed: keep a `max(updated_at)` watermark (or an event-id watermark over `events`) and only recompute signatures for candidates touched since the last pass, plus the ones still marked pending.
2. Load all `published:*` sync keys with one query (`WHERE key LIKE 'published:%'`) instead of one query per candidate.
3. As a smaller win, create the `MessageDigest` once per pass.

### M2. Daily summary closes old issues with a full search per past day

`closePreviousDailySummaries` (`publish/PublicationLoop.java:266-326`) reads every `scan_completed` event, then for each past date and for both stage and production titles calls `findIssueByTitle` twice (scan summary and report). `findIssueByTitle` lists issues (up to 100 per page) each time. That is `4 * days_of_history` GitHub calls once a day, and it grows without bound.

Fixes:
1. Only close what can still be open: remember the last date already closed (`sync_state`) and process only dates after it, or list open daily issues once with a title prefix filter and close those that are not today's.
2. Read `scan_completed` events with an `id >` watermark rather than from 0.

### M3. Unbounded `events` table, and JSON scans over it

- No retention exists for `events` (no `DELETE FROM events`).
- `openIntents` (`store/SqlReader.java:211-219`) is `NOT EXISTS (SELECT 1 FROM events d WHERE d.type = ? AND json_extract(d.detail_json, '$.intent') = e.id)`. There is no index on the JSON field, so for every `intent` event SQLite scans every `intent_done` event and parses JSON: O(intents x dones). It is called by `GitHubReconciler` and by CI timeout handling.
- `commandApplied` (`:222-229`) scans all `command_applied` events with `json_extract(detail_json, '$.id')`.
- `countEvents(type, since)` (`:185`) filters on `ts` after using `events_type (type, id)`; there is no `ts` index.

Fixes:
1. Add a migration `V3__perf_indexes.sql` with expression indexes so the JSON lookups become index probes, for example:
   ```sql
   CREATE INDEX events_intent_done_ref
     ON events (json_extract(detail_json, '$.intent')) WHERE type = 'intent_done';
   CREATE INDEX events_command_applied_id
     ON events (json_extract(detail_json, '$.id')) WHERE type = 'command_applied';
   CREATE INDEX events_type_ts ON events (type, ts);
   ```
   Use the exact type strings from `EventTypes`. The query expressions must match the index expressions character for character for SQLite to use them, so keep the JSON path constants shared (`Intent.INTENT_FIELD`).
2. Decide an events retention policy (for example drop or archive rows older than N days for types that are only used for reporting). That needs a product decision because some features read history (`eventsOf` with `EVENT_SCAN` 500 and 1000 only needs the most recent rows, which is already cheap via `events_bug (bug_id, id)`).

### M4. Missing index for prerequisite dependents, and per-job graph walks in the dispatcher

- `candidate_prerequisites` has primary key `(bug_id, prerequisite_bug_id)`. `dependentsOf` (`store/SqlReader.java:87`) filters on `prerequisite_bug_id`, so it cannot use the key and scans the table.
- `Dispatcher.dispatch` (`dispatch/Dispatcher.java:152-156`) calls `dependsOnSecurity` for every queued job whose candidate is not already security. That is a breadth-first walk with one `dependentsOf` and one `candidate()` query per node, per queued job, every 5s. After a first scan (30 days of upstream commits by default, `scan.since`) the queue can be hundreds of triage jobs.

Fixes:
1. `CREATE INDEX candidate_prereq_by_prereq ON candidate_prerequisites (prerequisite_bug_id, bug_id);`
2. Load the edge table once per dispatch (`SELECT bug_id, prerequisite_bug_id FROM candidate_prerequisites`) and the security flags of the involved candidates, then compute reachability in memory. Skip the walk entirely when the table is empty.
3. Add `CREATE INDEX candidates_issue_number ON candidates (issue_number)` (used by `candidateByIssue`; the table is small today, so this is low priority).

### M5. Per-candidate writes on every watcher cycle for triage

`LedgerWatcher.processTriageResults` (`:496-504`) calls `ensureTriageJob` for every `DISCOVERED` candidate every 60s. Each call generates a ULID and opens a write transaction (`insertJob` with the unique "one active job" index absorbing the duplicate). For a backlog of hundreds of discovered candidates this is hundreds of serialised writer-thread round trips per minute that mostly do nothing. `checkTriageCompletion` then loads the latest job (with `result_json`).

Fixes:
1. Do the cheap read first: `store.activeJob(bugId, TRIAGE)` / `latestJob`, and only open a write transaction when no triage job exists. The scan already creates the first triage job at discovery time (`scan/DailyScheduler.java:265-276`), so this path is only a safety net.
2. Batch the remaining inserts into one `store.run` transaction.
3. Avoid selecting `result_json` unless the job is `SUCCEEDED` (see L2).

---

## 3. Lower impact (do after the above, or when profiling shows them)

### L1. SQLite access pattern

- Prepared statements are created and discarded for every call (`SqlReader.list`, `SqliteWriter` at `:52`). Cache `PreparedStatement`s per connection (the writer has a single connection and thread, so this is straightforward) or enable the driver's statement cache.
- `first(...)` materialises the whole result list to return one row. For primary-key lookups this is harmless; for `ORDER BY ... LIMIT` queries the SQL already limits. Not worth changing on its own.
- `inTransaction` issues `PRAGMA synchronous` and `BEGIN IMMEDIATE` as two separate statements for every write, plus `COMMIT`. Only run the `PRAGMA` when the durability differs from the connection's current level.
- The watcher writes `last_heartbeat_at` as a separate transaction at the start of every cycle, and `last_watch_ok` plus cursors at the end. Merge them where possible.
- Pool of 4 read connections with a 30s wait (`SqliteStateStore.java:33-35`). If the number of concurrent readers grows (HTTP API plus loops), consider raising it. Not a problem today.
- Consider `PRAGMA cache_size` / `mmap_size` for read connections once the database is large. Measure first.

### L2. Job rows carry large blobs everywhere

`SELECT * FROM jobs` is used by every `jobsByState`, `latestJob`, `activeJob` and `jobsOf` caller, including ones that only need state or ids (`Dispatcher` counting in-flight jobs, `AlertEngine`, `DailyReportGenerator`). Move `result_json` into a separate column list that is only selected by callers that read the result (`checkTriageCompletion`, `evaluateG1`, `harvest`). A `jobSummary` projection used by the supervisor and dispatcher is enough; do not change the public `Job` record for the other callers in the first step.

### L3. `bugCommits` scans full history

`GitReader.bugCommits` (`git/GitReader.java:111-126`) runs `git log --grep=^<bugId>:` over the whole `ref` with no `--max-count`. It is used by `PrerequisiteService` (`bugOnBase` at `:71`, `findUpstreamCommitByBug` at `:253`) once per reported prerequisite. On the JDK history this is a long walk each time.

Fixes: use `-n 1` for `hasBug`; for `findByBug` the code wants the oldest match, so keep `--reverse` but add `--first-parent` if the upstream history is merge-based (check that this does not change the result), and bound it with `--since` when the dependent commit date is known. Cache positive results (a commit on base stays on base).

### L4. GitHub gateway request handling

- `DefaultGitHubGateway` sleeps for pacing inside `synchronized (lastContentWriteTime)` (`pace()`), so content writes from the watcher, publication loop and merge train serialise, including the sleep. This is intentional for GitHub's secondary rate limits, but the lock holder sleeps while others block on the monitor. Using a `ReentrantLock` or a rate-limiter (token bucket) makes the wait interruptible and visible, and lets read calls proceed.
- Most list endpoints use sequential pagination. Where a result is used only for membership (labels, remote branches), keep `per_page=100`; check that every list call sets it.
- Reuse one parsed `ObjectMapper` and one `HttpClient` (confirm; `CiTracker` and `MergeTrain` create their own `ObjectMapper`, `MergeTrain.processVersionBumpTrain` creates a new one per call at `:129`). Make them static fields.

### L5. Watcher bookkeeping that grows

- `pr_seen:<n>` sync keys (`LedgerWatcher.reconcileReviewsForPull`, `:442`) are never removed after a PR closes, so `sync_state` grows slowly. Remove them when the candidate reaches a terminal state.
- `ci_etag:<sha>` keys are likewise written per head SHA and never deleted.

### L6. `DefaultProcessRunner` per-process overhead

Three virtual threads per subprocess (stdout, stderr, stdin) and a `PATH` stat-walk per call (`resolved`, `:131-151`). The cost is small next to the fork itself, but it multiplies with the number of git calls in H4. Cache the resolved executable path per `PATH` value. This is a micro-optimisation: do it only if profiling after H4 still shows it.

---

## 4. Suggested order of work

| Step | Items | Why first |
|---|---|---|
| 1 | M3 (indexes), M4 (index), H2 (narrow sweep query) | Small, isolated, no behaviour change. They remove costs that grow with history, so they matter more over time than at first. |
| 2 | H1 (fetch coalescing and moving it out of `launch`) | Biggest latency and lease-risk item. |
| 3 | H3 + H4 (per-cycle snapshot, memoise gate evaluation) | Biggest steady-state reduction in API calls and subprocesses. Needs care: the watcher must still see changes made earlier in the same cycle (for example a branch pushed by `evaluateCiTimeouts`). Invalidate the snapshot entry after any write that changes the head. |
| 4 | M1, M2, M5 | Reduce publication and triage loop cost for large ledgers. |
| 5 | L1-L6 | Only with profiling evidence. |

## 5. Risks and things not to change

- Durability settings (`Durability.FULL` for job state transitions) are deliberate. Do not lower them for speed.
- `MirrorLock` serialisation of mutating git commands is a correctness requirement (architecture section 9). Reduce how often it is taken or how long it is held; do not remove it. Read-only git commands already run outside it.
- GitHub pacing and retry logic (`DefaultGitHubGateway`) protects against secondary rate limits. Any caching must not delay a security-relevant write (labels such as `jchaos-paused`, the control issue pause state): keep those paths uncached.
- Caching gate results is only safe if the key contains everything the gate reads: REVIEW job id, head SHA and the origin base SHA.
- Each new index adds write cost on `events`, the hottest table. The three event indexes are partial, so they only cost on inserts of the matching types.

## 6. What to measure before and after

1. Wall time per cycle of `LedgerWatcher.tick` and `PublicationLoop.tick` (add a debug timing line at the end of each, plus `skipped tick` WARN counts that already exist).
2. GitHub requests per cycle, split by endpoint and by 200 versus 304, from the gateway (`rateLimit()` remaining before and after a cycle is a quick check).
3. Number and total duration of git subprocesses per cycle (a counter in `DefaultProcessRunner.run`, which already records `duration`).
4. Time spent in `launch`, split into fetch, checkout and `podman run`.
5. Rows in `jobs`, `events`, `candidates`, `sync_state` on a production database, and `EXPLAIN QUERY PLAN` for `openIntents`, `commandApplied`, `dependentsOf` and `jobsByState` before and after the new indexes.
6. A load test on a seeded database: 1,000 candidates, 5,000 jobs, 200,000 events, 30 open PRs; compare cycle times before and after each step.
