-- jchaos state schema, copied from architecture/data-formats.md 14.1 (EventCatalogueTest compares the two).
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
