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

Each candidate gets one GitHub issue, created by the daily scan as soon as the candidate is discovered (before its
triage verdict exists):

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
| `cpu-security` | system | Set when the commit's triage result says `security: true` ([section 6](daily-scan.md)). Jobs with this label are prioritised and exempt from the open-PR ceiling. It has no effect on releases. |
| `jchaos-paused` | human, kill switch | Only valid on the control issue (`[jchaos] Control`, created by the daemon on first start and recorded in `sync_state` as `control_issue`). Pauses dispatching. Honoured in both modes. |

`backport-retry` and `backport-priority` do not exist. Retry and priority are not human decisions in this system.

**Label bootstrap.** At startup (after the recovery pass, before the scheduler resumes) the Gateway creates every label of
the table above that is missing, with idempotent calls (`POST /repos/{r}/labels`, ignoring "already
exists"). In stage mode this counts as a ledger write. `jchaosctl doctor` checks that all labels exist.

## 4.4 Watch cycle (every 60 s)

The watcher only considers issues labelled `backport` and PRs from `backport/*` branches.

1. **Issues**: `GET /repos/{r}/issues?labels=backport&state=all&since=<watermark>` with `If-None-Match`.
   A `304` response costs no rate limit. Process each changed issue: in both modes revert any edit of a system-owned
   label and ignore every other human change. The control issue is read for `jchaos-paused`.
2. **PRs**: list open PRs with head ref `backport/*`, again with ETag. For each PR whose `updated_at` or head SHA
   changed, fetch its reviews, only to reconcile the reviews the daemon itself posted
   ([section 3.4.4](daemon-design.md#344-github-reconciliation-cases)). Human reviews and comments are ignored. For each PR whose latest head SHA
   has no completed result in `ci_runs`, fetch the GitHub Actions run and its jobs for that SHA ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)).
3. **Local**: scan SQLite for jobs that completed since the last cycle and for candidates that became eligible.
4. **Decide**: the watcher applies the trigger table ([section 5.2](jobs-and-scheduling.md#52-trigger-table)) and inserts `jobs` rows. Insertion is
   idempotent through a unique key `(bug_id, kind, trigger_fingerprint)`, so a repeated cycle never double-spawns.
5. **Publish**: the GitHub Gateway pushes pending label, comment, and issue-body updates computed from SQLite.
6. Advance the watermark only after steps 1 to 5 commit, and subtract a 2-minute overlap to tolerate clock skew.

A full cycle needs roughly 2 to 3 conditional requests when nothing changed, which is far below the 5000/hour
authenticated limit. On `403/429` the gateway honours `Retry-After` and `X-RateLimit-Reset`, and the watcher skips cycles
until the window reopens.

## 4.5 SQLite schema (logical)

SQLite runs in WAL mode with `synchronous=NORMAL` and a 5 s busy timeout. Job state transitions, `READY` results, and
the `intent` and `intent_done` events are committed with `synchronous=FULL` ([section 3.4.5](daemon-design.md#345-supporting-requirements)). Schema changes use numbered migrations.

| Table | Key columns |
|-------|-------------|
| `candidates` | `bug_id` (PK), `title`, `upstream_commit` (the one commit of `openjdk/jdk` for the bug, [section 5.1.1](jobs-and-scheduling.md#511-one-upstream-commit-per-bug)), `security` (boolean), `triage_verdict` (`ACCEPT` / `EXCLUDE`), `triage_reason`, `status` ([section 4.2.1](#421-candidate-status)), `issue_number`, `branch`, `pr_number`, `ci_retriggers` (at most `limits.max-ci-retriggers`, enforced by the daemon, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)), `prerequisite_epoch`, `failure_reason`, `merge_commit`, `created_at`, `updated_at`. The upstream commit is stored in `candidates` and written to `job.json` ([section 5.1.1](jobs-and-scheduling.md#511-one-upstream-commit-per-bug)) |
| `candidate_prerequisites` | `bug_id`, `prerequisite_bug_id` (together PK), `prerequisite_commit`. Tracks prerequisite dependencies between candidates. `bug_id` remains `blocked` until `prerequisite_bug_id` is `merged` on `master`. If a prerequisite is not in `candidates` and not present on `master`, the daemon auto-discovers it ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)). |
| `jobs` | `job_id` (PK), `bug_id`, `kind` (`triage` / `author` / `review` / `fix` / `release`), `trigger_fingerprint`, `state` (`QUEUED` / `RUNNING` / `SUCCEEDED` / `FAILED` / `LOST` / `INTERRUPTED` / `CANCELLED`), `attempt`, `container_id`, `worktree_path`, `lease_until`, `not_before` (backoff), `started_at`, `finished_at`, `exit_code`, `failure_reason`, `result_json` |
| `ci_runs` | `pr_number`, `head_sha` (together PK), `run_id`, `base_sha` (the `master` tip contained in the head), `status`, `conclusion`, `failed_jobs_json`, `observed_at`. Cache of GitHub Actions results used by Merge Gate G3 and G4 (strict, no baseline) |
| `events` | Append-only audit trail: `ts`, `bug_id`, `job_id`, `type` (includes `intent` rows written before external side effects, [section 3.4.5](daemon-design.md#345-supporting-requirements)), `detail_json` |
| `daily_stats` | `day` (UTC date), `jobs_started`, `tokens_used`, `cost_used`, `turns_used` (the last three if reported by Bob; [section 14.1](data-formats.md#141-sqlite-schema-migration-v1__schemasql)). Reporting only; there are no caps. |
| `sync_state` | `key`, `value` (watermarks, ETags, last scan timestamps, upstream tip SHAs, `boot_id`) |

Unique constraints: one non-terminal job per `(bug_id, kind)` and one issue per `bug_id`. A `release` job has no bug, so its
`bug_id` column holds the scheduled release tag name, and its recorded state (`missed`, `cut`, `verifying`, `tagged`,
`verification_failed`, or `tag_conflict`), `release_branch`, `base_sha`, CI `run_id`, and resulting tag are stored in `sync_state` (`release:<tag>`).
The version-bump PR of a release ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)) is recorded under its own key
`release_bump:<tag>` (`bump_branch`, `bump_pr`, state). The concrete DDL is in [section 14](data-formats.md).
