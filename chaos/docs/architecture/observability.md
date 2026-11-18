[← Architecture overview](../architecture.md)

# 12. Observability

* **Structured JSON logs** with `job_id`, `bug_id`, `kind`, and `event` fields, rotated daily. Crash events include container `exit_code`, `oom_killed`, and `failure_reason`.
* **`events` table** as the audit trail: every state transition, trigger, gate result, push, merge, closure, and abnormal container termination.
* **Crash diagnostics**: on container crash or failure, `podman logs` is saved to `jobs/<job_id>/container-stderr.log` and `podman inspect` metadata is saved to `jobs/<job_id>/inspect.json`.
* **Daily report** issue comment: scans, commits triaged (`ACCEPT` / `EXCLUDE`, and how many flagged `security`), jobs started and finished by outcome (including crash, OOM and `LIMIT_REACHED` counts), PRs opened, merged, and closed, `duplicate_bug_commit` events, `CI_UNRELATED` outcomes and CI retrigger commits pushed, Bob cost and turns used (if reported; there is no global spend cap, only per-job caps), queue depth, and any release started, tagged, or `verification_failed`, and the status of the version-bump PR. In stage mode the report is prefixed `[stage]` and also gives the number of staged candidates and the number of operations the Gateway refused (`stage_blocked` events, which should be zero).
* **Alerting** (minimum viable): the daemon opens a single `[chaos] ALERT` issue, or comments on an existing one, when
  GitHub access fails for 15 minutes, disk is below the guard, a job is `LOST` twice, repeated OOM kills occur across multiple candidates, no scan has succeeded in 36 hours, Bob authentication or API errors occur 3 times in a row, a release branch or tag conflicts with an existing ref, or a release becomes `verification_failed` (including `VERSION_MISMATCH`, for example because the version-bump PR did not merge in time). Alerts are informational: nothing in production mode waits for them to be handled.
* **Heartbeat**: the watcher writes `last_watch_ok` into `sync_state` every cycle so `chaosctl doctor` and the alert rule can detect stalls.
