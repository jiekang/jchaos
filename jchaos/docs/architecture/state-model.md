[← Architecture overview](../architecture.md)

# 4. State Model: Hybrid Ledger

## 4.1 Responsibilities

SQLite holds internal job state and is authoritative for execution. GitHub Issues are the human-facing ledger. In both
modes the ledger is **read-only for humans**: the daemon publishes to it and ignores human labels and comments, apart
from the `jchaos-paused` kill switch ([section 3.5](daemon-design.md#35-operating-modes)). In stage mode a human reads
the ledger to review the triage, and does not write to it.

| Concern | SQLite (`state.db`) | GitHub Issues / PRs |
|---------|---------------------|----------------------|
| Job queue, attempts, leases, container IDs | **Authoritative** | Not stored |
| Candidate triage verdict and rationale | Authoritative copy | Rendered into the issue body |
| Lifecycle status of a backport | Authoritative | Mirrored as a `status:*` label |
| Human intent (the kill switch `jchaos-paused` only) | Cached | **Authoritative** |
| PR state, reviews, GitHub Actions build and test results | Cached (`ci_runs`) | **Authoritative** |
| Run statistics, scan history | Authoritative | Summarised in a daily report issue |

Rule: **the daemon never trusts a cached copy of human intent**. It re-reads labels from GitHub before acting on
them. A GitHub outage degrades the system to "continue running already-queued jobs, create nothing new".

## 4.2 One issue per candidate

Each candidate gets one GitHub issue, created by the publication pass ([section 4.4.1](#441-publication-pass)) within
one `watch.interval` of the scan that discovered the candidate (before its triage verdict exists):

* Title: `[backport] JDK-<id>: <summary>` (the summary is the upstream commit subject, since the daemon does not read JBS)
* Body: upstream commit link, JBS link, triage verdict, `security` flag and rationale once triage finishes, and a machine-readable block
  `<!-- jchaos:v1 {"bug_id":"JDK-...","commit":"..."} -->` that lets the watcher
  rebuild SQLite rows from GitHub if the database is lost.
* Release objects carry the same kind of marker, rendered only by the `Markers` class: the version-bump PR
  `<!-- jchaos:v1 {"release":"<tag>"} -->`, the `[jchaos] Release` issue `{"release":"<tag>","issue":"report"}`, and the
  `[jchaos] Release Failure` issue `{"release":"<tag>","issue":"failure"}` ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)).
* A comment that must exist only once (for example a review verdict for a head SHA) ends with the hidden line
  `<!-- jchaos:comment <key> -->`, where `<key>` is a deterministic name. The Gateway looks for that line before it
  posts, so a retry after a crash does not post the comment twice.
* Labels: `status:*` and `cpu-security` (system-owned).

### 4.2.1 Candidate status

`candidates.status` is one of the values below. The terminal states are `merged`, `excluded`, `closed`, and `failed`.
The issue of a candidate is **closed** when it reaches a terminal state (as completed for `merged`, as not
planned for the others, [section 8.4](pull-request-lifecycle.md#84-terminal-outcomes)), so open issues are only in-flight
work. Releases do not depend on candidate states ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)).

| Status | Meaning |
|--------|---------|
| `discovered` | Created by the scan, `triage` job queued or running |
| `staged` | Stage mode only: triage said `ACCEPT`, held until promotion |
| `excluded` | Triage said `EXCLUDE` (final, in both modes) |
| `blocked` | Accepted, but authoring is blocked by one or more prerequisite candidates that are not yet `merged` ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)). Also entered when an `author` or `fix` job returns `CANNOT_BACKPORT` with prerequisites |
| `queued` | Accepted (and any prerequisites are `merged`), waiting for an `author` slot |
| `authoring` | An `author` job is running or retrying |
| `pr_open`, `reviewing`, `fixing`, `merging` | PR lifecycle states of [section 8.1](pull-request-lifecycle.md#81-state-machine). `merging` is not mirrored as a label (it shows as `status:reviewing`) |
| `merged` | PR squash-merged into `master` |
| `closed` | PR closed by the daemon (reject, fix ceiling, stale) |
| `failed` | A `triage`, `author`, or `fix` job exhausted its attempts, an `author` or `fix` job returned `CANNOT_BACKPORT` without prerequisites, a prerequisite failed, is unresolved, forms a cycle, or exceeds `limits.max-prerequisite-depth`, or the PR's CI stayed unavailable with no retrigger left (`CI_UNAVAILABLE`, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). Final |

## 4.3 Label vocabulary

| Label | Owner | Meaning |
|-------|-------|---------|
| `backport` | system | Marks a candidate issue. The watcher only reads issues with this label (open and closed). |
| `status:discovered`, `status:staged`, `status:excluded`, `status:blocked`, `status:queued`, `status:authoring`, `status:pr-open`, `status:reviewing`, `status:fixing`, `status:merged`, `status:closed`, `status:failed` | system | Mirror of the SQLite state ([section 4.2.1](#421-candidate-status)). A human edit of these labels is ignored and reverted. `status:staged` marks an `ACCEPT` candidate held by stage mode until the daemon runs in production mode ([section 3.5.2](daemon-design.md#352-staged-candidates)). `status:blocked` means waiting for prerequisite backports. |
| `review:approved` | system | Set on the PR when the latest `review` job for the current head SHA returned `APPROVE`. Removed on any new push. |
| `ci:safe-to-merge` | system | Set on the PR when the daemon granted a CI waiver for the current head SHA: the `ci-assess` agent judged the failed tests unrelated to the PR and the daemon's checks passed ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). Removed on any new push. It is a **mirror** of the `ci_runs` waiver record for readers: the Merge Gate never reads it, and a human edit is reverted. |
| `cpu-security` | system | Set on candidate issues and PRs when the commit's triage result says `security: true` ([section 6](daily-scan.md)). Jobs with this label are prioritised and exempt from the open-PR ceiling. PR system labels are maintained and repaired while the PR is in flight. It has no effect on releases. |
| `jchaos-paused` | human, kill switch | Only valid on the control issue (`[jchaos] Control`, created by the daemon on first start and recorded in `sync_state` as `control_issue`). Pauses dispatching. Honoured in both modes. |

`backport-retry` and `backport-priority` do not exist. Retry and priority are not human decisions in this system.

**Label bootstrap.** At startup (after the recovery pass, before the scheduler resumes) the Gateway creates every label of
the table above that is missing, with idempotent calls (`POST /repos/{r}/labels`, ignoring "already
exists"), and the `[jchaos] Control` issue is created if it does not exist. In stage mode this counts as a ledger write.
`jchaosctl doctor` checks that all labels exist. If GitHub is unreachable at that moment the start is **not** refused:
the daemon logs a warning, and the publication pass ([section 4.4.1](#441-publication-pass)) repeats the same idempotent
bootstrap on every pass until it succeeds.

## 4.4 Watch cycle (every 60 s)

The watcher only considers issues labelled `backport` and PRs from `backport/*` branches.

1. **Issues**: `GET /repos/{r}/issues?labels=backport&state=all&since=<watermark>` with `If-None-Match`.
   A `304` response costs no rate limit. Process each changed issue: in both modes revert any edit of a system-owned
   label (skipping candidates with a pending publication whose `published:<bug_id>` signature differs from their current
   state, so a status transition is not flagged before the Publication Loop mirrors it) and ignore every other human
   change. The control issue is read for `jchaos-paused`: the watcher records the label's last observed state in
   `sync_state.control_label_paused` and acts only on a transition of the label (so it never reverts a CLI `pause`),
   mirroring `dispatch_paused` onto the label otherwise.
2. **PRs**: list open PRs with head ref `backport/*`, again with ETag. For each PR whose `updated_at` or head SHA
   changed, fetch its reviews, only to reconcile the reviews the daemon itself posted
   ([section 3.4.4](daemon-design.md#344-github-reconciliation-cases)). Human reviews and comments are ignored. For each PR whose latest head SHA
   has no completed result in `ci_runs`, fetch the GitHub Actions run and its jobs for that SHA ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)).
   For a completed run whose failed jobs are all test jobs on an approved PR (T15), also fetch the logs of the failed jobs and the recent runs of the same workflow on other refs, which become the `ci-failure.log`, `ci-run.json`, and `ci-history.json` of the `ci-assess` job. The logs are first stored in the daemon-private `ci-evidence/` copy that W3 checks against ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)).
3. **Local**: scan SQLite for jobs that completed since the last cycle and for candidates that became eligible.
4. **Decide**: the watcher applies the trigger table ([section 5.2](jobs-and-scheduling.md#52-trigger-table)) and inserts `jobs` rows. Insertion is
   idempotent through a unique key `(bug_id, kind, trigger_fingerprint)`, so a repeated cycle never double-spawns.
5. Advance the watermark only after steps 1 to 4 commit, and subtract a 2-minute overlap to tolerate clock skew.

The watcher writes to GitHub via the Gateway when reverting unmanaged or tampered labels on issues and PRs, mirroring pause state on the control issue, and driving the PR lifecycle (branch creation, PR opening, review comments/approvals, and squash merges). Publication of candidate issue bodies and labels, daily scan summaries, and daily reports is handled by the separate Publication Loop pass ([section 4.4.1](#441-publication-pass)).

A full cycle needs roughly 2 to 3 conditional requests when nothing changed, which is far below the 5000/hour
authenticated limit. On `403/429` the gateway honours `Retry-After` and `X-RateLimit-Reset`, and the watcher skips cycles
until the window reopens.

### 4.4.1 Publication pass

The **Publication Loop** runs every `watch.interval` (its own scheduled tick, never concurrent with itself, and
independent of the watcher, so a GitHub outage cannot stall the watch cycle). It computes everything it publishes from
SQLite and compares it with what it last published, so it calls GitHub only for what changed. It is the one place that
publishes candidates, the daily summary, and the daily report, and it is a reconciler: a crash at any point is repaired
by the next pass. Each pass:

1. **Bootstrap**, until it has succeeded once in this process: the labels and the control issue
   ([section 4.3](#43-label-vocabulary)).
2. **Candidates**: for each candidate whose published signature differs from its row, in this order (SQLite row first,
   GitHub second): create or adopt the issue by its marker and record `issue_number`
   ([section 3.4.4](daemon-design.md#344-github-reconciliation-cases)), set the system labels (`status:*`,
   `cpu-security`), rewrite the body (verdict, `security` flag, rationale), and close the issue if the status is terminal
   ([section 4.2.1](#421-candidate-status)). Only then is the signature recorded in `sync_state` as `published:<bug_id>`.
   The signature is a digest of the issue title, body, labels, and open or closed state, so a crash between the GitHub
   calls and the signature repeats the idempotent calls on the next pass and never duplicates anything.
3. **Daily scan summary**: when a `scan_completed` event is newer than `sync_state.summarised_scan`, post the
   `[jchaos] Daily scan YYYY-MM-DD` issue (prefixed `[stage]` in stage mode) of the UTC date of that scan ([section 6](daily-scan.md)), listing the counts of the scan and the candidates created on that date, then record the event id
   in `summarised_scan`. Several scans on one UTC date share one issue. Because candidate issues are created in step 2
   first (with 5 s pacing between calls), the Daily scan issue appears after all candidate issues of that scan.
4. **Daily report**: for the previous UTC day, the first pass after 00:00 UTC posts the report
   ([section 12](observability.md#12-observability)) as a comment on that day's summary issue (or as a separate `[jchaos] Daily report YYYY-MM-DD` issue, prefixed `[stage]` in stage mode, if no scan summary issue exists for that date) and records the date in
   `sync_state.last_report_date`. On the very first start of the daemon, `last_report_date` is initialized to yesterday without posting a report. After downtime that spans several midnights only the latest missed day is reported.
5. **Progress comments**: so that a person can follow a candidate by reading GitHub, the events after
   `sync_state.progress_cursor` that concern a candidate are posted as a timeline comment (a bullet per event, with its
   UTC time) on the candidate issue and, for events of the PR phase (review, fix and CI assessment jobs, CI runs and
   retriggers, the merge gates, branch updates), on the PR too. The events of one target in one pass are one comment, so
   the pass makes one call per issue or PR, not per event. Only events that tell a person something are posted: triage
   verdict, status changes, prerequisites, job start, end and failure, accepted results with the agent's summary,
   rejected results, PR opened, merged and closed, CI and merge gate events. A comment carries the dedupe key
   `progress:<last event id>`, and the cursor moves only after every comment of the pass has been posted, so a crash or a
   failed call repeats the same comments and never duplicates one. An event of a candidate whose issue does not exist yet
   holds the cursor until step 2 has created the issue. Text that comes from agents or upstream commits is sanitized,
   flattened to one line, and cut short. A pass covers at most 50 posted events, the next pass continues. The first
   pass that finds no `progress_cursor` only sets it to the newest event, so the history before it is not posted.

Failure handling: a failed call is logged (without secrets) and retried by the next pass. One failing candidate does not
block the others, and a pass stops after three consecutive failed calls. A pass in which every GitHub call failed and at
least one was tried is an outage: the first such pass records `sync_state.github_unreachable_since` and a
`github_unreachable` event, and the first pass with a successful call clears the key. The alert rule of
[section 12](observability.md#12-observability) reads that key.

## 4.5 SQLite schema (logical)

SQLite runs in WAL mode with `synchronous=NORMAL` and a 5 s busy timeout. Job state transitions, `READY` results, and
the `intent` and `intent_done` events are committed with `synchronous=FULL` ([section 3.4.5](daemon-design.md#345-supporting-requirements)). Schema changes use numbered migrations.

| Table | Key columns |
|-------|-------------|
| `candidates` | `bug_id` (PK), `title`, `upstream_commit` (the one commit of `openjdk/jdk` for the bug, [section 5.1.1](jobs-and-scheduling.md#511-one-upstream-commit-per-bug)), `security` (boolean), `triage_verdict` (`ACCEPT` / `EXCLUDE`), `triage_reason`, `status` ([section 4.2.1](#421-candidate-status)), `issue_number`, `branch`, `pr_number`, `ci_retriggers` (at most `limits.max-ci-retriggers`, enforced by the daemon, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)), `prerequisite_epoch`, `failure_reason`, `merge_commit`, `created_at`, `updated_at`. The upstream commit is stored in `candidates` and written to `job.json` ([section 5.1.1](jobs-and-scheduling.md#511-one-upstream-commit-per-bug)) |
| `candidate_prerequisites` | `bug_id`, `prerequisite_bug_id` (together PK), `prerequisite_commit`. Tracks prerequisite dependencies between candidates. `bug_id` remains `blocked` until `prerequisite_bug_id` is `merged` on `master`. If a prerequisite is not in `candidates` and not present on `master`, the daemon auto-discovers it ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)). |
| `jobs` | `job_id` (PK), `bug_id`, `kind` (`triage` / `author` / `review` / `fix` / `ci-assess` / `release`), `trigger_fingerprint`, `state` (`QUEUED` / `RUNNING` / `SUCCEEDED` / `FAILED` / `LOST` / `INTERRUPTED` / `CANCELLED`), `attempt`, `container_id`, `worktree_path`, `lease_until`, `not_before` (backoff), `created_at`, `started_at`, `finished_at`, `exit_code`, `failure_reason`, `result_json` |
| `ci_runs` | `pr_number`, `head_sha` (together PK), `run_id`, `base_sha` (the `master` tip contained in the head), `status`, `conclusion`, `failed_jobs_json`, `observed_at`, `waiver_job_id`, `waived_jobs_json`. Cache of GitHub Actions results used by Merge Gate G3 and G4 (strict, no baseline). The two `waiver_*` columns are empty unless the daemon granted a CI waiver for this head SHA and run ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). They are the only authority for G4 beyond a green run |
| `events` | Append-only audit trail: `ts`, `bug_id`, `job_id`, `type` (includes `intent` rows written before external side effects, [section 3.4.5](daemon-design.md#345-supporting-requirements)), `detail_json` |
| `daily_stats` | `day` (UTC date), `jobs_started` (launches: a retry counts again), `tokens_used`, `cost_used`, `turns_used` (only `cost_used` is written, from `bob.jsonl`; Bob reports no tokens or turns, so the other two stay empty; [section 14.1](data-formats.md#141-sqlite-schema-migration-v1__schemasql)). Reporting only; there are no caps. |
| `sync_state` | `key`, `value` (watermarks, ETags, last scan timestamps, upstream tip SHAs, `boot_id`) |

Unique constraints: one non-terminal job per `(bug_id, kind)` and one issue per `bug_id`. A `release` job has no bug, so its
`bug_id` column holds the scheduled release tag name, and its recorded state (`missed`, `cut`, `verifying`, `tagged`,
`verification_failed`, or `tag_conflict`), `release_branch`, `base_sha`, CI `run_id`, and resulting tag are stored in `sync_state` (`release:<tag>`).
The version-bump PR of a release ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)) is recorded under its own key
`release_bump:<tag>` (`bump_branch`, `bump_pr`, state). The concrete DDL is in [section 14](data-formats.md).
