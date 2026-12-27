-- Job retention sweep support (performance-plan H2).
ALTER TABLE jobs ADD COLUMN swept_at TEXT;   -- ISO-8601 instant when the job directory was swept, NULL if unswept

-- Partial index for failed-job worktree sweep: jobs with an unswept worktree.
CREATE INDEX jobs_failed_sweep ON jobs (finished_at)
  WHERE state = 'FAILED' AND worktree_path IS NOT NULL;

-- Partial index for succeeded-job directory sweep: jobs whose directory was never swept or was swept before re-running.
CREATE INDEX jobs_succeeded_sweep ON jobs (finished_at)
  WHERE state = 'SUCCEEDED' AND (swept_at IS NULL OR swept_at < finished_at);
