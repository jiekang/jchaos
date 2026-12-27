[← Architecture overview](../architecture.md)

# 14. Data Formats

This section holds the machine-validated formats that an implementation must reproduce exactly: the SQLite V1 schema,
the agent job and result schemas, the operator command files, the `sync_state` keys, and the `events.type` catalogue.
Text templates (issue bodies, PR bodies, daily summary, tag message) and the `jchaosctl` output are **not** specified here and are
decided during implementation within the constraints of the sections that own them. All timestamps are UTC
ISO-8601 text (`2027-01-19T02:00:00Z`).

## 14.1 SQLite schema, migration `V1__schema.sql`

Applied by Flyway ([section 3.1.1](daemon-design.md#311-quarkus-building-blocks)). Connection pragmas:
`journal_mode=WAL`, `synchronous=NORMAL` (raised to `FULL` for the transactions listed in
[section 3.4.5](daemon-design.md#345-supporting-requirements)), `busy_timeout=5000`, `foreign_keys=ON`.

```sql
CREATE TABLE candidates (
  bug_id             TEXT PRIMARY KEY CHECK (bug_id GLOB 'JDK-[0-9][0-9][0-9][0-9][0-9][0-9][0-9]*'),
  title              TEXT NOT NULL,
  upstream_commit    TEXT NOT NULL CHECK (length(upstream_commit) = 40),   -- first openjdk/jdk commit of the bug
  security           INTEGER NOT NULL DEFAULT 0 CHECK (security IN (0, 1)),
  triage_verdict     TEXT CHECK (triage_verdict IN ('ACCEPT', 'EXCLUDE')),
  triage_reason      TEXT,
  status             TEXT NOT NULL CHECK (status IN (
                       'discovered', 'staged', 'excluded', 'blocked', 'queued', 'authoring',
                       'pr_open', 'reviewing', 'fixing', 'merging',
                       'merged', 'closed', 'failed')),
  issue_number       INTEGER UNIQUE,                                       -- one issue per bug
  branch             TEXT,
  pr_number          INTEGER UNIQUE,
  ci_retriggers      INTEGER NOT NULL DEFAULT 0 CHECK (ci_retriggers >= 0),  -- limit: limits.max-ci-retriggers
  prerequisite_epoch INTEGER NOT NULL DEFAULT 0,
  failure_reason     TEXT,
  merge_commit       TEXT,
  created_at         TEXT NOT NULL,
  updated_at         TEXT NOT NULL
) STRICT;
CREATE INDEX candidates_status ON candidates (status);

CREATE TABLE candidate_prerequisites (
  bug_id              TEXT NOT NULL REFERENCES candidates (bug_id),
  prerequisite_bug_id TEXT NOT NULL REFERENCES candidates (bug_id),
  prerequisite_commit TEXT NOT NULL CHECK (length(prerequisite_commit) = 40),
  PRIMARY KEY (bug_id, prerequisite_bug_id),
  CHECK (bug_id <> prerequisite_bug_id)
) STRICT;

CREATE TABLE jobs (
  job_id              TEXT PRIMARY KEY,                                    -- ULID
  bug_id              TEXT NOT NULL,                                       -- release jobs: the release tag name
  kind                TEXT NOT NULL CHECK (kind IN ('triage', 'author', 'review', 'fix', 'release')),
  trigger_fingerprint TEXT NOT NULL,
  state               TEXT NOT NULL CHECK (state IN (
                        'QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED', 'LOST', 'INTERRUPTED', 'CANCELLED')),
  attempt             INTEGER NOT NULL DEFAULT 1,
  container_id        TEXT,
  worktree_path       TEXT,
  lease_until         TEXT,
  not_before          TEXT,                                                -- persisted backoff
  created_at          TEXT NOT NULL,
  started_at          TEXT,
  finished_at         TEXT,
  exit_code           INTEGER,
  failure_reason      TEXT,
  result_json         TEXT,
  UNIQUE (bug_id, kind, trigger_fingerprint)                               -- idempotent trigger insertion
) STRICT;
-- one non-terminal job per (bug, kind)
CREATE UNIQUE INDEX jobs_one_active ON jobs (bug_id, kind)
  WHERE state IN ('QUEUED', 'RUNNING', 'LOST', 'INTERRUPTED');
CREATE INDEX jobs_state ON jobs (state, kind);

CREATE TABLE ci_runs (
  pr_number        INTEGER NOT NULL,
  head_sha         TEXT NOT NULL CHECK (length(head_sha) = 40),
  run_id           INTEGER,
  base_sha         TEXT,                                                   -- master tip contained in the head
  status           TEXT,                                                   -- GitHub run status, or 'not_started' (daemon-set, T14)
  conclusion       TEXT,                                                   -- GitHub run conclusion
  failed_jobs_json TEXT,
  observed_at      TEXT NOT NULL,
  PRIMARY KEY (pr_number, head_sha)
) STRICT;

CREATE TABLE events (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  ts          TEXT NOT NULL,
  bug_id      TEXT,
  job_id      TEXT,
  type        TEXT NOT NULL,                                               -- catalogue in 14.5
  detail_json TEXT
) STRICT;
CREATE INDEX events_bug ON events (bug_id, id);
CREATE INDEX events_type ON events (type, id);

CREATE TABLE daily_stats (
  day          TEXT PRIMARY KEY,                                           -- UTC date, YYYY-MM-DD
  jobs_started INTEGER NOT NULL DEFAULT 0,
  tokens_used  INTEGER,                                                    -- if reported by Bob
  cost_used    REAL,                                                       -- Bobcoins, if reported
  turns_used   INTEGER                                                     -- if reported
) STRICT;

CREATE TABLE sync_state (
  key   TEXT PRIMARY KEY,
  value TEXT NOT NULL
) STRICT;
```

Conventions the schema relies on:

* A job's `state` moves `QUEUED` to `RUNNING` to `SUCCEEDED`, `FAILED`, or `CANCELLED`. `LOST` and `INTERRUPTED` are
  transient: the next supervisor tick returns the **same row** to `QUEUED` (attempt unchanged). A `FAILED` outcome with
  attempts left is also recorded as an event and returns the same row to `QUEUED` with `attempt + 1` and
  `not_before` set. The row stays `FAILED` only when the attempts are exhausted. A job that produces a fresh run for a
  later trigger (a new `fix` for another head, a repeated `author` after `prerequisite_epoch` changes) is a **new row**
  with a different `trigger_fingerprint`.
* The **order of status mirror**: the candidate row is updated first, the label afterwards ([section 4.3](state-model.md#43-label-vocabulary)).
* `daily_stats.jobs_started` counts launches, so a retry of a job counts again. `cost_used` is the sum of the `stats.session_costs`
  of the last `result` line of the `bob.jsonl` of each reaped job, on the UTC day of the reap. Bob reports no token or turn count,
  so `tokens_used` and `turns_used` are never written and stay `NULL`.
* No foreign keys point at `jobs.bug_id`, because release jobs store a tag name there.

### 14.1.1 Migration `V2__ci_assess.sql` (CI assessment and waiver)

Added for [section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver). `V1__schema.sql` is never edited. SQLite cannot
alter a `CHECK`, so the migration rebuilds `jobs` (create the new table, copy the rows, drop the old table, rename, recreate
the indexes of V1) with the kind list extended, and adds two nullable columns to `ci_runs`:

```sql
-- jobs: same columns, constraints, UNIQUE and indexes as V1, with
--   kind TEXT NOT NULL CHECK (kind IN ('triage', 'author', 'review', 'fix', 'ci-assess', 'release'))

ALTER TABLE ci_runs ADD COLUMN waiver_job_id    TEXT;   -- the ci-assess job whose verdict was accepted (W1 to W6), NULL if no waiver
ALTER TABLE ci_runs ADD COLUMN waived_jobs_json TEXT;   -- JSON array of the failed test job names the waiver covers
```

G4 holds for a head SHA when the run's test jobs all succeeded, or when `waiver_job_id` is set and `waived_jobs_json`
equals the set of failed jobs of `failed_jobs_json`. The row is keyed by `(pr_number, head_sha)`, so a waiver cannot apply
to any other head. The number of assessments of a PR is derived from the `jobs` rows (`kind = 'ci-assess'`), so no counter
column is added.

### 14.1.2 Migration `V3__job_sweep.sql` (retention sweeps)

Lets the supervisor find the finished jobs that still need cleanup without reading every finished job. It adds one nullable
column and two partial indexes:

```sql
ALTER TABLE jobs ADD COLUMN swept_at TEXT;   -- when the job directory of a SUCCEEDED job was swept, NULL if not yet

CREATE INDEX jobs_failed_sweep ON jobs (finished_at)
  WHERE state = 'FAILED' AND worktree_path IS NOT NULL;
CREATE INDEX jobs_succeeded_sweep ON jobs (finished_at)
  WHERE state = 'SUCCEEDED' AND (swept_at IS NULL OR swept_at < finished_at);
```

A `FAILED` job is swept when its `worktree_path` is cleared. A `SUCCEEDED` job is swept when `swept_at` is set; a job that is
run again and finishes later has `swept_at < finished_at` and is swept again. The supervisor reads these rows through
`StateReader.failedJobsToSweep` and `succeededJobsToSweep` (no `result_json`), at most once a minute.

## 14.2 `sync_state` keys

| Key | Value |
|-----|-------|
| `boot_id` | Kernel boot ID at the last startup ([section 3.4.2](daemon-design.md#342-detecting-a-reboot)) |
| `mode` | The operating mode (`stage` or `production`) at the last startup. A startup with a different `jchaos.mode` writes `mode_changed` |
| `last_watch_ok`, `last_heartbeat_at` | Timestamp of the last successful watch cycle (heartbeat), and timestamp written at the start of every watch cycle to indicate watcher liveness |
| `last_scan_ok`, `last_scan_started`, `last_scan_at`, `scan_failed_since` | Timestamps of the daily scan completion/started/catch-up and of the current daily scan failure |
| `scan_since` | The fixed first-scan start date |
| `upstream_tip`, `upstream_jdk_tip` | SHA of `refs/remotes/upstream-jdk/master` at the last scan (the high-water mark, [section 6](daily-scan.md)) |
| `issues_watermark`, `issues_etag`, `prs_etag` | Watcher watermark and conditional-request validators ([section 4.4](state-model.md#44-watch-cycle-every-60-s)) |
| `control_issue`, `daily_issue`, `alert_issue` | Issue numbers of `[jchaos] Control`, the current daily summary, and the alert issue |
| `published:<bug_id>` | Digest of the candidate issue (title, body, labels, open or closed) as last published by the Publication Loop ([section 4.4.1](state-model.md#441-publication-pass)); written after the GitHub calls succeeded |
| `summarised_scan` | Id of the last `scan_completed` event whose daily summary was posted |
| `last_report_date` | UTC date (`YYYY-MM-DD`) of the last daily report posted |
| `progress_cursor` | Id of the last event the progress comments on candidate issues and PRs have covered ([section 4.4.1](state-model.md#441-publication-pass)) |
| `github_unreachable_since` | Timestamp of the first failed Publication Loop pass of the current GitHub outage; absent when GitHub is reachable (alert after 15 minutes) |
| `dispatch_paused` | `true` after the operator command `pause` or the appearance of the `jchaos-paused` label, `false` after `resume` or the removal of the label (the `PAUSE` file is a separate kill switch, [section 3.3](daemon-design.md#33-lifecycle-and-recovery)). The watcher mirrors the value onto the control issue label |
| `control_label_paused` | `true` while the watcher last saw the `jchaos-paused` label on the control issue. Only a change of the label against this value is a human action; otherwise the watcher sets the label to match `dispatch_paused` |
| `dispatch_paused_until` | End of a Bob-outage pause, or empty |
| `pause_file_seen` | `true` while the dispatcher last saw the `PAUSE` file. A change against this value writes `paused` or `resumed` with source `file` |
| `bob_unavailable_streak` | Consecutive Bob auth or outage failures (alert at 3) |
| `release:<tag>` | JSON `{"state","release_branch","base_sha","ci_run_id","tag","reason"}`, `state` one of `missed`, `cut`, `verifying`, `tagged`, `verification_failed`, `tag_conflict`. `release-verify` moves `verification_failed` to `verifying` with a new `release_branch` and `base_sha` ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)) |
| `release_bump:<tag>` | JSON `{"state","bump_branch","bump_pr","base_sha"}`, `state` one of `opened`, `merged`, `closed` ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)) |

## 14.3 Agent job input and result

* **`job.json`** is validated against `jchaos/skills/jchaos-job-contract/job.schema.json` (`jchaos.job.v1`) before the
  daemon starts a container, so the daemon never launches an agent with an invalid input. Example for a `review`:

```json
{
  "schema": "jchaos.job.v1",
  "job_id": "01JABCDEF0123456789XYZ0123",
  "kind": "review",
  "bug_id": "JDK-8212345",
  "attempt": 1,
  "build_jobs": 5,
  "timeout_min": 60,
  "upstream_commit": "0123456789abcdef0123456789abcdef01234567",
  "branch": "backport/JDK-8212345-fix-npe",
  "base_sha": "89abcdef0123456789abcdef0123456789abcdef",
  "head_sha": "fedcba9876543210fedcba9876543210fedcba98",
  "pr_number": 12,
  "test_targets": ["test/jdk/java/util/HashMap/Foo.java"],
  "feedback": [{ "source": "review", "file": "review-1234567.md" }]
}
```

* **`job.json` for a `fix` job** carries `kind`, `bug_id`, `attempt`, `build_jobs`, `timeout_min`, `upstream_commit`, `branch`, `base_sha`, `head_sha`, `pr_number`, `ci_retriggers_left`, and `feedback` (an array of `{source, file}`, where source is `review`, `ci`, `conflict`, or `ci-assessment`).
* **`result.json`** is validated against `jchaos/skills/jchaos-job-contract/result.schema.json` (`jchaos.result.v1`,
  [section 7.3](agent-containers.md#73-resultjson-contract)). Both schemas use JSON Schema draft 2020-12 and are copied onto the
  daemon's classpath at build time ([development guide](../development.md#34-build-checks)). For `review` jobs, `head_sha` is optional in the agent's output and is injected by the daemon from the trusted launch context into the stored `result_json`.
* **`job.json` for a `ci-assess` job** carries `kind`, `bug_id`, `attempt`, `timeout_min`, `upstream_commit`, `branch`, `head_sha` (the approved PR head), `base_sha`, `pr_number`, and `ci_run_id`, and no `build_jobs` or `test_targets`. Its `feedback` entries are the daemon-written `ci-failure.log` (untrusted), `ci-run.json`, and `ci-history.json` (GitHub-reported). The daemon never trusts these copies for its decision: it re-reads the failed job set from `ci_runs`, and it checks `evidence` against its own private copy of the log (`$JCHAOS_HOME/ci-evidence/<pr_number>-<head_sha>-<run_id>/ci-failure.log`, [section 9](workspaces-and-git.md)), from which the job-directory file is copied at launch.

```json
{
  "schema": "jchaos.job.v1",
  "job_id": "01JABCDEF0123456789XYZ0456",
  "kind": "ci-assess",
  "bug_id": "JDK-8212345",
  "attempt": 1,
  "timeout_min": 30,
  "upstream_commit": "0123456789abcdef0123456789abcdef01234567",
  "branch": "backport/JDK-8212345-fix-npe",
  "base_sha": "89abcdef0123456789abcdef0123456789abcdef",
  "head_sha": "fedcba9876543210fedcba9876543210fedcba98",
  "pr_number": 12,
  "ci_run_id": 987654321,
  "feedback": [
    { "source": "ci", "file": "ci-failure.log" },
    { "source": "ci", "file": "ci-run.json" },
    { "source": "ci", "file": "ci-history.json" }
  ]
}
```

* **`result.json` of a `ci-assess` job** (`kind` `ci-assess`, outcome `UNRELATED` / `RELATED` / `INCONCLUSIVE`) adds two
  fields, `confidence` (`HIGH` / `MEDIUM` / `LOW`) and `failures`, an array with one entry per failed job:

```json
{
  "schema": "jchaos.result.v1",
  "kind": "ci-assess",
  "bug_id": "JDK-8212345",
  "outcome": "UNRELATED",
  "confidence": "HIGH",
  "summary": "Both failures are a runner timeout in an unrelated jtreg group; the same jobs fail on two other refs.",
  "failures": [
    { "job": "test (linux-x64, jdk/tier1 part 2)", "verdict": "unrelated", "category": "infrastructure",
      "evidence": "java.net.SocketTimeoutException: Read timed out", "note": "Fails the same way on backport/JDK-8200001-x." }
  ]
}
```

  The schema requires `confidence` and a non-empty `failures` array (with `job`, `verdict`, `category`, `evidence`, and `note` required on every item) for this kind, forbids `head_sha`, `prerequisites`, `build`, and `tests`, and ties
  `outcome` to `failures[].verdict` (`unrelated`, `related`, or `unknown`): `UNRELATED` only when every verdict is `unrelated`, `RELATED` only when at least one is `related`, and `INCONCLUSIVE` only when at least one is `unknown` and none is `related`. `category` is one of `flaky-test`,
  `infrastructure`, `preexisting`, `unrelated-area`, `caused-by-change`, and is not tied to `verdict` (the daemon takes no decision from it). `evidence` is at most 500 characters.
* The daemon applies checks the schemas cannot express: `head_sha` equals the tip of the delivered `result.bundle` (and descends from `base_sha`), `bug_id` and `kind`
  equal the job's, `prerequisites[].commit` exists upstream and its subject starts with the bug ID
  ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)), and a `fix` result of
  `CI_UNRELATED` is accepted only while `ci_retriggers_left` was above 0, and, for a `ci-assess` result, the waiver
  conditions W1 to W6 of [section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver) (the `failures[].job` set equals the failed jobs
  in `ci_runs`, and every `evidence` string occurs verbatim in the daemon's private copy of `ci-failure.log`, never the job-directory file). A `ci-assess` result that fails these checks is
  still a valid result (it is recorded and shown to the next `fix` job as `ci-assessment.md`), it just grants no waiver. Feedback files are named
  `review-<review_id>.md`, `ci-failure.log`, `ci-run.json`, `ci-history.json`, `ci-assessment.md`, and `conflict.txt`.
  The `feedback[].source` of a file is `review`, `ci` (`ci-failure.log`, `ci-run.json`, `ci-history.json`), `conflict`, or
  `ci-assessment` (`ci-assessment.md`), so a `fix` agent can tell untrusted assessor output from CI logs.

## 14.4 Operator command files

`jchaosctl` writes `$JCHAOS_HOME/commands/<epoch-millis>-<ulid>.json.tmp` and renames it to `.json` (atomic). The
daemon's supervisor tick processes the files in name order, validates each against the schema below (validated directly
in code via `OperatorCommand.parse`), applies it through the `StateStore` writer, writes an `events` row, and deletes the
file. Files over 64 KiB, non-UTF-8 files, or files failing schema validation are rejected, moved to `$JCHAOS_HOME/commands/rejected/`,
and emit a `command_rejected` event (which never echoes file content; only validated ULID and command name are recorded).
Symlinks and directories are ignored.

Applying is idempotent: the `id` of an applied command is recorded in its `command_applied` event, and a file whose `id`
is already recorded is simply deleted. The daemon asks the state store `StateReader.commandApplied(id)`, which looks for a
`command_applied` event whose `detail_json` `id` equals the given one (a JSON lookup over the events of that type, which
are few: one per operator command, and no index or table is added). For commands with side effects outside SQLite (`scan-now`
and `gc`), the daemon executes the action first, writes `command_applied` in the store, and deletes the file; an interrupted run
repeats the idempotent action on the next tick. A crash after the `command_applied` event and before the file is deleted leaves
the file, and the next tick deletes it as already applied. Only `command_applied` ids count: a rejected file is moved, not replayed,
and a crash between its `command_rejected` event and the move may write a second `command_rejected` event for the same `id`, which is
accepted. The `id` is a ULID: its first character is `0` to `7`, because the 48-bit timestamp never exceeds
`7ZZZZZZZZZ` (the daemon's `Ulid.isValid` applies the same rule).

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "jchaos.command.v1",
  "type": "object",
  "required": ["schema", "id", "ts", "command", "args"],
  "additionalProperties": false,
  "properties": {
    "schema":  { "const": "jchaos.command.v1" },
    "id":      { "type": "string", "pattern": "^[0-7][0-9A-HJKMNP-TV-Z]{25}$" },
    "ts":      { "type": "string", "format": "date-time" },
    "command": { "enum": ["pause", "resume", "cancel", "scan-now", "release-verify", "gc"] },
    "args":    { "type": "object" }
  },
  "allOf": [
    { "if": { "properties": { "command": { "const": "cancel" } } },
      "then": { "properties": { "args": { "type": "object", "required": ["bug_id"], "additionalProperties": false,
                "properties": { "bug_id": { "type": "string", "pattern": "^JDK-[0-9]{7,}$" } } } } } },
    { "if": { "properties": { "command": { "const": "release-verify" } } },
      "then": { "properties": { "args": { "type": "object", "required": ["tag", "branch"], "additionalProperties": false,
                "properties": { "tag": { "type": "string", "minLength": 1 },
                                "branch": { "type": "string", "pattern": "^release/.+" } } } } } },
    { "if": { "properties": { "command": { "enum": ["pause", "resume", "scan-now", "gc"] } } },
      "then": { "properties": { "args": { "type": "object", "additionalProperties": false } } } }
  ]
}
```

| Command | Effect |
|---------|--------|
| `pause`, `resume` | Stop or resume dispatching. `jchaosctl` also creates or removes `$JCHAOS_HOME/PAUSE` itself, so the pause works while the daemon is down |
| `cancel` | Cancel all non-terminal jobs of the bug in SQLite, kill any running containers, and set candidate `closed` (if it has a PR) or `failed` with `failure_reason = CANCELLED` (if no PR). Closing remote PRs and issues on GitHub is handled asynchronously by reconciliation/publication |
| `scan-now` | Run the daily scan immediately |
| `release-verify` | For a release in `verification_failed`, with a replacement branch the operator created. Accepted only if the branch name starts with `release/<tag>-`, it exists on `origin`, its head is reachable from `master`, and `make/autoconf/version-numbers` at its head matches the scheduled version and date. The daemon records the head as `base_sha`, resets attempts, sets the release `verifying`, and runs the normal verify and tag steps ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). Rejected (`command_rejected`) otherwise |
| `gc` | Run the disk guard collection now ([section 9](workspaces-and-git.md)) |

## 14.5 `events.type` catalogue

Types are lower-case snake_case. The catalogue only grows: a type is never renamed or reused. `detail_json` is an
object. Fields marked in the table are the minimum, and more may be added.

| Group | Type | Written when | `detail_json` minimum |
|-------|------|--------------|-----------------------|
| Daemon | `daemon_started`, `daemon_stopped` | Startup and shutdown | `mode`, `boot_id`, `version` |
| | `reboot_detected` | `boot_id` differs at startup | `old`, `new` |
| | `recovery_pass` | Recovery pass finished | `steps` (per step: `ok`, `repaired`) |
| | `mode_changed` | Stored mode differs from `jchaos.mode` | `from`, `to` |
| | `db_rebuilt` | `state.db` was unusable and rebuilt | `reason` |
| | `backup_done`, `disk_guard` | Daily backup, disk guard action | `path` or `free_gb` |
| Commands | `command_applied`, `command_rejected` | An operator command was processed | `id`, `command`, `reason` for rejection |
| | `paused`, `resumed` | Dispatcher pause state changed | `source` (`file`, `label`, `command`, `bob_outage`) |
| Scan | `scan_started`, `scan_completed` | Daily scan | `since`, `tip`, counts of commits, new candidates, skipped (no bug ID) |
| | `duplicate_bug_commit` | A further commit for an already-known bug appeared later and is not backported ([section 5.1.1](jobs-and-scheduling.md#511-one-upstream-commit-per-bug)) | `commit` |
| Candidate | `candidate_created` | Row inserted | `upstream_commit`, `source` (`scan`, `prerequisite`) |
| | `status_changed` | Any status transition | `from`, `to`, `reason` |
| | `triage_verdict` | Triage result accepted | `outcome`, `security` |
| | `prerequisite_added`, `prerequisite_unresolved` | Prerequisite recorded, or failed to resolve | `prerequisite_bug_id`, `commit` |
| Job | `job_queued`, `job_started`, `job_succeeded`, `job_failed`, `job_lost`, `job_interrupted`, `job_cancelled` | Job state transitions | `kind`, `attempt`, `failure_reason` (failed), `exit_code`; `job_started` of a `ci-assess` job also `pr_number`, `head_sha`, `ci_run_id` (the trusted inputs of waiver condition W1, [section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)) |
| | `container_crash` | Abnormal container end | `exit_code`, `oom_killed`, `failure_reason` |
| | `bob_unavailable` | Bob authentication or outage error | `streak` |
| | `result_accepted`, `result_rejected` | `result.json` checked | `outcome`, or `errors` |
| GitHub | `intent`, `intent_done` | Before and after an external side effect ([section 3.4.5](daemon-design.md#345-supporting-requirements)) | `action`, `target` (deterministic name), `result`, `intent` (pairing id in `intent_done`) |
| | `github_unreachable`, `rate_limited` | Access failure (once per outage, [section 4.4.1](state-model.md#441-publication-pass)), rate limit hit | `since` or `reset_at` |
| | `label_reverted` | A human edit of a system label was reverted | `label` |
| | `stage_blocked` | The Gateway refused an operation in stage mode | `operation`, `target` |
| Pull request | `branch_pushed`, `pr_opened`, `review_posted` | Gateway side effects completed | `branch`, `pr`, `head_sha` |
| | `ci_run_observed` | CI results recorded | `head_sha`, `run_id`, `conclusion`, `failed_jobs` |
| | `gate_evaluated` | Merge Gate evaluated | `head_sha`, per gate `G1` to `G5` pass or fail |
| | `ci_retrigger` | CI retriggered: the failed jobs of the run re-run, or an empty retrigger commit pushed | `head_sha`, `count`, `cause` (`ci_unrelated`, `ci_unavailable`, `ci_failed` for a release), `method` (`rerun_failed_jobs`, only for a re-run), `run_id` (a release) |
| | `ci_assessed` | A `ci-assess` result was accepted as valid | `head_sha`, `run_id`, `outcome`, `confidence`, `failed_jobs` |
| | `ci_waiver_granted`, `ci_waiver_refused` | The daemon applied W1 to W6 to an assessment | `head_sha`, `run_id`, `jobs` (granted), or `condition` (`W1` to `W6`, refused) |
| | `ci_assess_unavailable` | A `ci-assess` job exhausted its attempts, so T8 proceeds | `head_sha`, `run_id`, `failure_reason` |
| | `branch_updated`, `pr_merged`, `pr_closed` | Train update, merge, closure | `merge_commit` or `reason` |
| | `janitor` | The stale-PR pass acted | `action`, `pr` |
| Release | `release_missed` | A due entry was superseded | `tag` |
| | `release_bump_opened` | Version-bump PR opened | `tag`, `pr` |
| | `release_branch_cut`, `release_verifying`, `release_tagged` | Release steps | `tag`, `base_sha`, `branch`, `run_id` |
| | `verification_failed`, `tag_conflict` | Release could not be tagged | `tag`, `reason` (for example `CI_FAILED`, `CI_TIMED_OUT`, `CI_NOT_STARTED`, `RELEASE_JOB_FAILED`, `VERSION_MISMATCH`) |
| | `release_verified` | `release-verify` applied | `tag`, `branch`, `base_sha` |
| Alerts | `alert_raised` | The alert issue was opened or commented on | `rule`, `issue`, `dedupe` (the key that stops the same alert from being raised again) |
