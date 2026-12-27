-- CI assessment and waiver, architecture/data-formats.md 14.1.1. V1__schema.sql is never edited.
-- SQLite cannot alter a CHECK: rebuild jobs with the kind list extended (same columns, constraints, UNIQUE and indexes
-- as V1), keeping every row.
CREATE TABLE jobs_v2 (
  job_id              TEXT PRIMARY KEY,                                    -- ULID
  bug_id              TEXT NOT NULL,                                       -- release jobs: the release tag name
  kind                TEXT NOT NULL CHECK (kind IN ('triage', 'author', 'review', 'fix', 'ci-assess', 'release')),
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
INSERT INTO jobs_v2 (job_id, bug_id, kind, trigger_fingerprint, state, attempt, container_id, worktree_path,
                     lease_until, not_before, created_at, started_at, finished_at, exit_code, failure_reason,
                     result_json)
  SELECT job_id, bug_id, kind, trigger_fingerprint, state, attempt, container_id, worktree_path,
         lease_until, not_before, created_at, started_at, finished_at, exit_code, failure_reason,
         result_json
  FROM jobs;
DROP TABLE jobs;
ALTER TABLE jobs_v2 RENAME TO jobs;
-- one non-terminal job per (bug, kind)
CREATE UNIQUE INDEX jobs_one_active ON jobs (bug_id, kind)
  WHERE state IN ('QUEUED', 'RUNNING', 'LOST', 'INTERRUPTED');
CREATE INDEX jobs_state ON jobs (state, kind);

ALTER TABLE ci_runs ADD COLUMN waiver_job_id    TEXT;   -- the ci-assess job whose verdict was accepted (W1 to W6), NULL if no waiver
ALTER TABLE ci_runs ADD COLUMN waived_jobs_json TEXT;   -- JSON array of the failed test-* job names the waiver covers
