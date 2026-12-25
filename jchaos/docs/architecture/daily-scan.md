[← Architecture overview](../architecture.md)

# 6. Daily Scan

Runs at the configured time (in UTC, default 02:00 UTC) and after any downtime longer than 24 h. If a daily scan fails or is missed (e.g. after a host suspend), a separate scheduled task (`ScanRetryScheduler`) retries and runs catch-up scans every 5 minutes until it completes successfully. It is deterministic code in the daemon. **It makes
no judgement about any commit.** Every commit is decided by an agent in a `triage` job, and the scan only enumerates,
deduplicates, and publishes. The daemon does not read JBS. The only upstream repository is `openjdk/jdk`: the scan never
reads `openjdk/jdk11u`, and it does not decide when releases happen (releases follow a fixed schedule,
[section 5.4](jobs-and-scheduling.md#54-release-and-tagging)).

1. **Fetch**: update the bare mirror from `openjdk/jdk` (`git fetch --prune --no-tags`, under the mirror lock,
   [section 9](workspaces-and-git.md)), and record the new tip SHA of `refs/remotes/upstream-jdk/master` in `sync_state`.
2. **Enumerate**: list commits on `refs/remotes/upstream-jdk/master` only (no other upstream branch is scanned) since the
   stored high-water mark, with `git rev-list --first-parent --reverse <stored tip>..<new tip>`. On the very first scan there
   is no mark, and the scan lists the commits whose **committer date** is on or after the **`scan.since`** date (default:
   30 days before the first run, stored in `sync_state` so it does not move). If the stored tip is **not an ancestor** of
   the new tip (an upstream force-push or history rewrite), the scan raises an alert, falls back to the committer-date rule
   from `scan.since`, and skips every bug already in `candidates`. Extract the JBS id from the subject line (`^\d{7}:`). Commits without an id (merges,
   version bumps, tag commits) are counted in the daily summary and ignored. Skip any bug already in `candidates`: a
   further commit for such a bug is not backported. It raises an alert, is logged as an `events` row of type
   `duplicate_bug_commit`, and is counted in the daily summary
   ([section 5.1.1](jobs-and-scheduling.md#511-one-upstream-commit-per-bug)). Candidates created for
   prerequisites ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)) are not found by this scan and ignore
   `scan.since`.
3. **Create candidates**: insert one `candidates` row per new bug (status `discovered`). Its
   issue ([section 4.2](state-model.md#42-one-issue-per-candidate)) is created by the Publication Loop within one
   `watch.interval` ([section 4.4.1](state-model.md#441-publication-pass)); the scan itself writes nothing to GitHub. Content-creating calls to GitHub are paced at 5 seconds, with backoff on secondary rate limits if a large scan creates many issues. The issue is closed when the candidate reaches a
   terminal state ([section 4.2.1](state-model.md#421-candidate-status)). Trigger T1 then inserts one `triage` job for it
   ([section 5.2](jobs-and-scheduling.md#52-trigger-table)). There is **no deterministic filter**: not for
   already-present fixes, files absent from JDK 11, JDK version relevance, or apply checks. The `triage-patch` skill does
   all of this. The verdict is `ACCEPT` or `EXCLUDE`, together with a `security` flag ([section 7.3](agent-containers.md#73-resultjson-contract)).
4. **Security classification**: a commit gets `security = true`, and the `cpu-security` label, only when its triage
   result says `security: true`. The label means priority and exemption from the open-PR ceiling
   ([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)). It has no effect on releases.
5. **Publish the list**: the Publication Loop ([section 4.4.1](state-model.md#441-publication-pass)) creates or updates the
   candidate issues and posts one daily summary issue
   (`[jchaos] Daily scan YYYY-MM-DD`, dated by the UTC date of the scan, shared by several scans of that date) listing counts and links for accepted, excluded, triage pending, skipped
   (no JBS id), and security items, plus the next scheduled release and its date
   ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). The summary reflects the state when the scan
   completed, so most items are still "triage pending"; the verdicts are on the candidate issues, and the daily report
   of the next UTC day ([section 12](observability.md#12-observability)) is posted as a comment on the summary (a day
   without a summary issue, for example because the host was suspended through the scan, gets its report as a separate
   issue instead). This is the
   human-readable "list of issues to consider for backporting". It is a report, not an approval gate. In production
   mode the stale-PR janitor ([section 8.4](pull-request-lifecycle.md#84-terminal-outcomes)) runs after the scan too.
6. **Queue** (production mode): when a triage result is `ACCEPT`, the candidate is queued automatically and the
   `author` job (T2) may start **immediately**, with no veto window. `EXCLUDE` is final: the candidate becomes
   `excluded` and nothing further happens to it. Humans have no control over a candidate in production mode, only the
   operator kill switches ([section 3.5](daemon-design.md#35-operating-modes)).

In **stage mode** ([section 3.5](daemon-design.md#35-operating-modes)) steps 1 to 5 run unchanged, including all `triage`
jobs, and step 6 is replaced: accepted candidates are held with status `staged` and no `author` job is created. The
daily summary is prefixed `[stage]` and gives the number of staged candidates, so a human can review the triage
before the daemon is promoted to production mode. No release starts in stage mode.

**Volume.** Because every commit is triaged by an agent, the triage load is one 15-minute job per new commit. The
first scan after `scan.since` can queue hundreds of triage jobs, which drain at the concurrency cap
([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)) in the background.
