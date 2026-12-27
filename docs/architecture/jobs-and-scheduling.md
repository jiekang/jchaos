[← Architecture overview](../architecture.md)

# 5. Jobs, Triggers, and Scheduling

## 5.1 Job kinds

| Kind | Runs in container | Skill | Input | Output (`result.json` and worktree) |
|------|-------------------|-------|-------|-------------------------------------|
| `triage` | yes, for **every** new candidate (there is no deterministic filter) | `triage-patch` | Upstream commit (from `openjdk/jdk`, [section 5.1.1](#511-one-upstream-commit-per-bug)). The agent fetches JBS itself | Verdict `ACCEPT` / `EXCLUDE`, `security` flag, rationale, optional `prerequisites`, suggested test targets |
| `author` | yes | `backport-author` | Candidate, fresh worktree on the `master` tip | Local branch `backport/JDK-<id>-<slug>` with commits, adaptation notes, build and test summary (multicast test targets are excluded from container test verification for `author` and `fix`). `CANNOT_BACKPORT` may carry `prerequisites` ([section 5.3.1](#531-prerequisite-sequencing-and-cascading-failures)) |
| `review` | yes | `backport-reviewer` | PR head SHA, upstream commit | Verdict `APPROVE` / `REQUEST_CHANGES` / `REJECT`, findings list, test evidence (the re-run `tests.targets`) |
| `fix` | yes | `backport-author` (fix mode) | PR branch, outstanding feedback or conflict | Additional commits on the existing PR branch and response notes (`READY`), `CANNOT_BACKPORT`, or `CI_UNRELATED` when a CI failure is not caused by the PR ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) |
| `ci-assess` | yes | `ci-failure-assessor` | Approved PR head SHA, the failed test jobs of its CI run (`ci-failure.log`, `ci-run.json`, `ci-history.json`), upstream commit, read-only worktree at the PR head ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)) | Verdict `UNRELATED` / `RELATED` / `INCONCLUSIVE`, `confidence`, and one entry per failed job with category and verbatim log evidence. No commits, no bundle. The daemon, not the agent, decides whether this becomes a CI waiver |
| `release` | yes | none (deterministic script `jchaos/scripts/release.sh`, no agent) | Scheduled release tag whose date is due ([section 5.4.1](#541-release-schedule)), detached worktree at the head of the release branch `release/<tag>-<short-sha>` (equal to `base_sha`, the `master` tip when the branch was cut) | No `result.json`. The exit code (0 pass, non-zero fail) and `/workspace/job/release.log` of the `make images` and version-string check. The daemon records the outcome, and the annotated release tag is created only if the verification succeeds ([section 5.4](#54-release-and-tagging)). |

Daily ingestion, GitHub synchronisation, gate evaluation, pushes, merges, and tagging are **daemon-side deterministic
code**, not agent jobs. The PR build and test gate is not a job at all: it is run by GitHub Actions and read back by the
Merge Gate ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). Agents are used only where judgement or code adaptation is needed.

### 5.1.1 One upstream commit per bug

A candidate is one bug (`candidates.bug_id`) and one upstream commit (`candidates.upstream_commit`): the first commit
on the `openjdk/jdk` mainline whose subject starts with `<7-digit id>:`. The system does not support a bug that was
split into several upstream commits. Every further commit with that bug ID, whether it appears in the same scan or
later, is **not** backported: it raises an alert, is recorded as an `events` row of type `duplicate_bug_commit`, and is
counted in the daily summary. An operator who wants such a change can handle it outside the system.

## 5.2 Trigger table

The watcher ([section 4.4](state-model.md#44-watch-cycle-every-60-s)) inserts a job when, and only when, one of these conditions is newly true.
`trigger_fingerprint` is the value that makes the condition idempotent. In stage mode ([section 3.5](daemon-design.md#35-operating-modes))
only T1 applies, and a candidate that would trigger T2 is held as `staged` instead. In both modes the
watcher reacts to no human input: labels and comments on candidates and PRs are ignored, and only system-owned state
and the operator kill switches count. (T3 and T6, which reacted to human retry labels and human review comments, and
T10, which reacted to the stage-mode labels `backport-skip` and `backport-accept`, no longer exist, and their numbers
are not reused.)

| # | Observed change | Job | Fingerprint |
|---|-----------------|-----|-------------|
| T1 | New candidate (every commit, no filter) | `triage` | `bug_id + upstream_commit` |
| T2 | Candidate's triage verdict is `ACCEPT` (or, after promotion, a `staged` candidate is released), it has no branch or PR, and **all of its prerequisites are `merged`** (a `blocked` candidate qualifies when its last prerequisite becomes `merged`) | `author` | `bug_id + attempt + prerequisite_epoch` |
| T4 | PR opened by the daemon and not yet reviewed at its current head SHA. A new head that is only a daemon sync commit (a `master` merge commit made by `update-branch` or a `fix` conflict merge whose first parent is the reviewed head) is **not** re-reviewed, and G1 carries over to it (see the merge train in [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) | `review` | `pr_number + head_sha` |
| T5 | Reviewer verdict `REQUEST_CHANGES` | `fix` | `pr_number + review_id` |
| T7 | The PR at the head of the merge train does not contain the current `master` tip (base drift) | Clean merge: no job, the daemon updates the branch. Conflict: `fix` | `pr_number + base_sha` |
| T8 | The CI run for the PR head completes with any failed build or test job (G3 or G4, with no baseline tolerance) and a conclusion other than `cancelled` or `timed_out` (those are T14), **except** when T15 applies and its `ci-assess` job has not yet ended. T8 also fires after T15 when no waiver was granted (verdict `RELATED` or `INCONCLUSIVE`, a refused waiver, or a `ci-assess` job that failed) | `fix` (with `ci-failure.log`, and `ci-assessment.md` if an assessment exists). If the agent returns `CI_UNRELATED`, the daemon runs the failed jobs of the run again (an empty retrigger commit only if there is no completed run to re-run), at most `limits.max-ci-retriggers` (default 2) times per PR | `pr_number + head_sha`, followed by `:r<n>` once the PR has `ci_retriggers = n` above 0. A re-run keeps the head and the run id, so without the count a second failure of the same head would be a duplicate and nothing would act on it |
| T9 | A date in the release schedule is due and its release is not yet recorded ([section 5.4.1](#541-release-schedule)) | `release` (the daemon first cuts the release branch, and the merge train keeps running) | `release_tag + base_sha` |
| T13 | `release.version-bump-days` (default 1) before a scheduled release date, the `master` tree does not yet carry that release's version ([section 5.4.2](#542-version-bump)) | no job (the daemon opens the version-bump PR) | `release_tag` |
| T14 | The CI run for the PR head did not start within `ci.start-timeout`, concluded `cancelled` or `timed_out`, or did not complete within `ci.timeout` ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). This is an infrastructure fault, not a PR fault, so there is no failed job and no log to give an agent | no job (the daemon runs the failed jobs of a completed run again, or pushes an empty retrigger commit if no run started or the run is still in progress, counted against `limits.max-ci-retriggers`. When none is left, it closes the PR and the candidate becomes `failed` with `failure_reason = "CI_UNAVAILABLE"`) | `pr_number + head_sha` |
| T15 | The CI run for the PR head completes with `conclusion = failure`, **every** failed job is a test job, G1 holds for the head (the PR is `review:approved`), `ci.waiver.enabled` is `true`, and fewer than `limits.max-ci-assessments` (default 3) `ci-assess` jobs have run for the PR ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). A failed build job, an unapproved PR, and the version-bump PR never trigger it | `ci-assess`. If the daemon's checks W1 to W6 pass on the result, it records a CI waiver for this head and run (G4 is then met) and sets `ci:safe-to-merge`. Otherwise T8 starts | `pr_number:head_sha:run_id` |
| T11 | Reviewer verdict `APPROVE` | no job (evaluated directly in `MergeGate` for G1 and merges via the merge train, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) | n/a |
| T12 | Gates G1 to G5 all hold | no job (daemon merges, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) | n/a |

A `fix` job has a ceiling of **3 attempts per PR** (`limits.max-fix-attempts`, counting every `fix` job including those
that end in `CI_UNRELATED`, but not `ci-assess` jobs). A PR that exhausts them, receives a `REJECT`, or sits without
progress for 14 days is closed by the daemon with a comment explaining why, and its candidate becomes `closed`
([section 4.2.1](state-model.md#421-candidate-status)). A PR whose CI is unavailable (T14) with no retrigger left is closed
the same way, but its candidate becomes `failed` with `failure_reason = "CI_UNAVAILABLE"`. `closed` and `failed` are final:
nothing in production mode reopens them.

## 5.3 Dispatch rules

The Dispatcher evaluates the queue every supervisor tick.

1. **Pause and mode**: if paused (the `PAUSE` file exists, `dispatch_paused` is `true`, or an active or unparseable `dispatch_paused_until` timestamp is in effect, failing closed), start nothing. In stage mode ([section 3.5](daemon-design.md#35-operating-modes)), start only `triage` jobs.
2. **Concurrency cap**: at most `limits.max-containers` (default **3**) running. One slot is reserved for `review`, `fix`, and `ci-assess`
   so that open PRs are never starved by a flood of new `author` jobs: while a `review`, `fix`, or `ci-assess` job runs or is queued,
   other job kinds (`author`, `triage`, `release`) cannot take the last slot (a running `review`, `fix`, or `ci-assess` fulfills the reservation). At most `limits.max-triage-containers` (default
   **2**) of the slots may run `triage` jobs, so a large triage backlog (such as after the first scan) cannot starve authoring.
3. **Per-bug exclusivity**: at most one non-terminal job per bug.
4. **Priority order**: `cpu-security` items, then `fix`, then `ci-assess` (an approved PR waiting on it is the closest to merging), then `review`, then `release`, then `triage`, then `author` by oldest
   discovery. Ties break on discovery time, job creation time, then job ID (so the order is total and deterministic). This keeps work already in flight moving before new work is started.
5. **Backoff and attempt accounting**: a failed job (`FAILED` state due to workload/agent crash, OOM, timeout, reaching the Bob turn or cost limit, or invalid result, see [section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies)) increments its `attempt` counter and requeues with the delays of `retry.backoff` (default 5 min, 30 min, 3 h; the last delay repeats) up to `limits.max-attempts` (default 3). Attempts are counted per candidate and job kind and are **derived from the `jobs` rows** (the `attempt` of the newest row of the same `(bug_id, kind)` and trigger lineage), so `candidates` has no attempt counter. Infrastructure faults (`LOST` / `INTERRUPTED`, and Bob authentication or API outage errors) do not increment `attempt`. `LOST` / `INTERRUPTED` requeue with zero delay as soon as the system recovers, and a Bob authentication or outage error pauses the dispatcher for `bob.outage-pause` (default 15 minutes) first (after 3 consecutive occurrences the daemon also raises an alert, [section 12](observability.md#12-observability)). A `triage`, `author`, or `fix` job that exhausts its attempts makes the candidate `failed`, which is final. A `review` job that exhausts its attempts does **not**: the candidate stays `reviewing`, the same head SHA is not reviewed again (its fingerprint is unchanged), a new head SHA gets a new `review` (T4), and the operator can end the candidate with `cancel`. A `ci-assess` job that exhausts its attempts does **not**: it is advisory, so it records `ci_assess_unavailable` and the PR continues on T8 ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). The same holds for an `author` or `fix` result of `CANNOT_BACKPORT` **without** `prerequisites`. A `CANNOT_BACKPORT` **with** `prerequisites` makes the candidate `blocked` instead ([section 5.3.1](#531-prerequisite-sequencing-and-cascading-failures)) and consumes no attempt.
6. **Open-PR ceiling**: at most `limits.max-open-prs` (default **15**) open backport PRs (counted as candidates in `pr_open`, `reviewing`, `fixing`, or `merging`). When reached, new `author` jobs
   wait, except `cpu-security` ones (running `author` jobs do not yet have a PR and are bounded by the concurrency cap). `review`, `fix`, and `ci-assess` jobs are unaffected, so existing PRs can always
   reach a terminal state. There is **no daily cap** on author jobs: the concurrency cap and this ceiling are the only
   throttles, and the ceiling bounds reviewer load and merge-conflict churn. The ceiling is a **soft limit**: a candidate
   stays `authoring` from the end of its `author` job until the publication loop pushes the branch and opens the PR, and
   it is not counted in that window, so an `author` job that starts in it can open one PR above the ceiling. The
   daemon accepts this overshoot (it is bounded by the concurrency cap) and does not count
   candidates that await publication.

### 5.3.1 Prerequisite Sequencing and Cascading Failures

To ensure backports apply cleanly and compile successfully, prerequisite relationships are strictly sequenced by the daemon:

* **Reporting**: A `triage` result (`ACCEPT`) or an `author` or `fix` result of `CANNOT_BACKPORT` may carry
  `prerequisites`, a list of `{ "bug_id": "JDK-<id>", "commit": "<full sha>" }` objects ([section 7.3](agent-containers.md#73-resultjson-contract)).
  The daemon verifies each entry: the commit must exist on the upstream mainline of the mirror and its subject must start with
  that bug ID. If `commit` is missing or fails the check, the daemon falls back to `git log --grep='^<id>:'` on the
  upstream ref with no date limit and takes the **oldest** match. If nothing matches, the dependent candidate becomes
  `failed` with `failure_reason = "PREREQUISITE_UNRESOLVED (<bug-id>)"`. An entry whose bug is already on `master`
  (`git log --grep` on `master`) is dropped.
* **Blocking**: A candidate with accepted but unmerged prerequisites is held in the `blocked` status (rows in
  `candidate_prerequisites`). Its Trigger T2 is suppressed and no `author` job is queued. When an `author` or `fix` job
  returns `CANNOT_BACKPORT` with prerequisites, the candidate becomes `blocked` and **no attempt is consumed**. For a `fix` job
  the daemon also closes the PR with a comment and deletes its branch, and the later `author` job starts from scratch with a fresh branch suffix.
* **Promotion**: When the last unmerged prerequisite of a `blocked` candidate becomes `merged` on `master`, the candidate's status transitions to `queued`, triggering T2 to create and schedule an `author` job (the `prerequisite_epoch` of its fingerprint is incremented, so the repeat is a new job).
* **Cascading Failure**: If any prerequisite of a candidate transitions to a terminal failed state (`failed`, `excluded`, or `closed`), the dependent candidate immediately transitions to `failed` with `failure_reason = "PREREQUISITE_FAILED (<prerequisite-bug-id>)"`, and any active jobs for it are cancelled. This failure cascades recursively to all dependent candidates.
* **Auto-Discovery**: A prerequisite that is neither tracked in `candidates` nor present on `master` becomes a new candidate with status `discovered` (its `upstream_commit` is the verified commit above, regardless of `scan.since`), which triggers a `triage` job (T1). Its issue is created like any other.
* **Depth and cycles**: The chain of prerequisites of one candidate is limited to **`limits.max-prerequisite-depth`** (default 5). Adding an edge that would exceed it, or that would close a cycle (the prerequisite already depends, directly or transitively, on the dependent), makes the dependent candidate `failed` with `failure_reason = "PREREQUISITE_DEPTH"` or `"PREREQUISITE_CYCLE"`.
* **Priority**: A prerequisite inherits the `cpu-security` flag of the dependent candidate for dispatch priority and the open-PR ceiling exemption.


## 5.4 Release and tagging

Each release gets its own **release branch**, and the release tag is created **on that branch**, never on a backport
branch, on `master` itself, or on the `jchaos` branch. The branch pins the exact commit being verified and tagged, so
`master` is **never frozen**: the merge train ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) keeps merging backports into `master` while a release is built, verified, and tagged.
Release branches are named `release/<tag>-<short-sha>`, where `<tag>` is the release tag name and `<short-sha>` is the
first 12 characters of `base_sha` (for example `release/jdk-11.0.34-ga-1a2b3c4d5e6f`). The `release` job (T9) and the
daemon-side tagging proceed as follows.

### 5.4.1 Release schedule

Releases follow a **fixed schedule** that mirrors the upstream OpenJDK critical patch update (CPU) dates for JDK 11:
the **third Tuesday of the month**. They do not depend on any upstream tag, on `openjdk/jdk11u`, or on the state of any
candidate. The schedule is the list `release.schedule` ([section 10.1](configuration-and-operations.md#101-jchaosproperties-defaults)),
one `<date>=<version>` entry per release, and the tag name is `jdk-<version>-ga` (with `repo.tag-prefix` if set). The
default is the 2027 schedule of the JDK release calendar:

| Date (third Tuesday) | Version | Release tag |
|----------------------|---------|-------------|
| 2027-01-19 | 11.0.34 | `jdk-11.0.34-ga` |
| 2027-02-16 | 11.0.35 | `jdk-11.0.35-ga` |
| 2027-04-20 | 11.0.37 | `jdk-11.0.37-ga` |
| 2027-05-18 | 11.0.38 | `jdk-11.0.38-ga` |
| 2027-06-15 | 11.0.39 | `jdk-11.0.39-ga` |
| 2027-07-20 | 11.0.40 | `jdk-11.0.40-ga` |
| 2027-08-17 | 11.0.41 | `jdk-11.0.41-ga` |
| 2027-10-19 | 11.0.43 | `jdk-11.0.43-ga` |
| 2027-11-16 | 11.0.44 | `jdk-11.0.44-ga` |
| 2027-12-21 | 11.0.45 | `jdk-11.0.45-ga` |

There is no entry for March and September, the months of the feature releases (the upstream version numbers 11.0.36 and
11.0.42 are not used). The schedule is configuration, not computed, because the calendar is subject to change and the
version numbers do not increase by one per month. The operator edits `release.schedule` and restarts the daemon to
change it ([section 10.1](configuration-and-operations.md#101-jchaosproperties-defaults)). The default covers only 2027,
and the operator adds the entries for each later year. The daemon does not warn when no future entry remains, and no
release is made after the last entry.

**When a release is due (T9).** An entry is *due* from 00:00 UTC on its date. T9 fires in the first watch
cycle in production mode in which an entry is due, is dated on or after `scan.since`, and has no `release:<tag>` record
in `sync_state`. If several entries are due at once (the daemon was down or in stage mode over a release date), only the
**latest** one is released, and each earlier due entry is recorded as `missed` in `sync_state` and listed in the daily
summary. Nothing is released retroactively for a date that has been superseded. There is **no parity rule**: the release
does not wait for any candidate, and it contains whatever has been merged into `master` at the moment it is cut.
Backports that merge afterwards belong to the next release. A release with no new merges since the previous one is still
cut and tagged.

1. **Cut the branch.** When T9 holds, the daemon records `base_sha` (the current `master` tip), writes an `intent`
   event, and pushes `release/<tag>-<short-sha>` pointing at `base_sha` through the Gateway (no new commit). It
   records the branch name and `base_sha` in `sync_state` (`release:<tag>`, state `cut`). From this moment `master` is
   free to move on, and later merges are not part of this release.
2. **Verify, in parallel.** Both checks run against the release branch and neither blocks the merge train. Both results are **strictly gating**:
   * **CI.** The push of the release branch starts an `OpenJDK GHA Sanity Checks` run ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)), because the
     workflow runs on every branch except `master` and `pr/*`. The Gateway finds it by `head_sha=base_sha`, `event=push`, **and**
     `head_branch` equal to the release branch (the CI lookup is encapsulated behind `ReleaseCiLocator` to isolate workflow matching and avoid speculative fallbacks if GitHub starts no run) and records
     the run in `sync_state`. For a release, the conclusion of every build and test job must be `success`, which is


     exactly the condition of Merge Gate G3 and G4 with no tolerance and **no CI waiver**: the CI assessor of [section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver) is never launched for a release branch, so a flaky test that the gate waived can still fail a release (the recovery below applies). A run that does not complete within `ci.timeout` is recorded as `timed_out`, and one that does not start within `ci.start-timeout` of the push as `not_started` (both are verification failures). Unlike a PR, a release branch is never retriggered with a commit, because the daemon adds no commit to it. A run that completed with a failed job is not a verification failure at once: the daemon runs the failed jobs of that run again (`POST /actions/runs/{run_id}/rerun-failed-jobs`), at most `limits.max-ci-retriggers` (default 2) times per run, and keeps waiting for it (`ci.timeout` is counted from the latest re-run). Only a run that is still failed after the last re-run, or that cannot be re-run, fails the verification. A replacement branch has a new run and a new count. Each re-run is recorded as a `ci_retrigger` event of the release (`cause` `ci_failed`, `run_id`, `count`).
   * **Release job.** The container runs `jchaos/scripts/release.sh` on a detached worktree at the release branch head
     (at `base_sha`), with no Bob, no secret, and no network. It executes the following checks in order:
     1. Verifies that `DEFAULT_VERSION_UPDATE` and `DEFAULT_VERSION_DATE` in `make/autoconf/version-numbers` match the scheduled release version update and date passed in `RELEASE_VERSION` and `RELEASE_DATE` (failure reason `VERSION_MISMATCH`, see [section 5.4.2](#542-version-bump)).
     2. Runs `configure` (failure reason `CONFIGURE_FAILED`) and `make images` (failure reason `BUILD_FAILED`, using `JOBS` from `limits.build-jobs`).
     3. Verifies that the built java executable exists at `build/*/images/jdk/bin/java` (failure reason `JAVA_MISSING` if not found or if multiple matches exist).
     4. Checks the built `java -version` output: reads the **first line** of `java -version`, extracts the quoted version string (`openjdk version "11.0.34" 2027-01-19` yields `11.0.34`), strips everything from the first `-` or `+` onward (`-internal`, `+<build>`), and requires an **exact match** with `RELEASE_VERSION` (so `11.0.3` or `11.0.34.1` do not match `11.0.34`; failure reason `JAVA_VERSION_MISMATCH`). The date, vendor string, and `java.version` property are not compared.
     The script writes full output to `/workspace/job/release.log` with the first line formatted as `RESULT: PASS` or `RESULT: FAIL <reason code>`, exiting 0 on pass and 1 on failure. The daemon copies the failure reason code and log into the failure issue. No agent is involved, so `BOB_API_KEY` is not passed to this container. A failed release job follows the normal attempt policy ([section 5.3](#53-dispatch-rules)) and reruns on the same release branch and the same `base_sha`. Once its attempts are exhausted, the failure is recorded.
3. **Tag, ONLY if verification succeeds.** When the release job has reached a terminal state and the CI run has completed:
   * **Success Case**: If the release job succeeds (exit code 0) AND the CI run succeeds (all build and test jobs conclude `success`), the daemon writes an `intent` event and creates the annotated tag (`jdk-<version>-ga` from the schedule, with `repo.tag-prefix` if set) on the release branch tip. The tag message records the version and scheduled date, the release branch, the `base_sha`, the previous release tag (if any), the backports merged since the previous release (candidates whose `merge_commit` is reachable from `base_sha` but not from the previous release's `base_sha`; the first 50, then "and N more"), and the successful verification summary. The daemon pushes the tag to `origin`, records it as `tagged` in `sync_state`, and creates a `[jchaos] Release <tag>` report issue. The scheduled release is considered done.
   * **Failure Case**: If either verification fails (the release job fails after attempts are exhausted, or any CI job fails, or CI times out or does not start), the daemon **MUST NOT** create the release tag. It writes a `verification_failed` event, leaves the release branch in place, raises an operator alert, and creates a detailed `[jchaos] Release Failure <tag>` issue holding the build logs and test errors. The release state is set to `verification_failed` in `sync_state`.
   * **Recovery (human)**: The system has **no automated repair** of a failed release. Because the Merge Gate applies the same strict CI condition as the release, a failure here normally means a flaky test, environment drift on the runners, a missing version bump, or a broken seed state, not a bad backport. A **human operator** resolves it outside the daemon: they put the fix on `master` (by direct push with the owner's ruleset bypass, or by merging a PR by hand), and they **create the replacement release branch themselves** with their own credential, at a `master` commit that carries the scheduled version, named `release/<tag>-<short-sha>` (any name starting with `release/<tag>-` is accepted). These are the **only** documented exceptions to "only the daemon writes `master`" and "only the daemon creates release branches". The daemon's Gateway never pushes to `master` and never creates the replacement branch. The operator then runs `jchaosctl release-verify <tag> <branch>`. The daemon accepts the command only if the release is `verification_failed`, the branch exists on `origin` and starts with `release/<tag>-`, its head is reachable from `master`, and `make/autoconf/version-numbers` at its head matches the scheduled version and date. It then records the branch head as the new `base_sha`, resets the attempt counter, sets the release state to `verifying`, and runs the same verification (the release job and the CI run of the branch head, which the operator's push started) and, only if both pass, the same tagging. A rejected command is recorded with the reason. This can be repeated until the JDK compiles and runs cleanly, so every published release tag is fully functional. A later scheduled release is independent of an earlier one that is still `verification_failed`. The failure issue names the failing CI jobs or the `release.sh` step and its reason code (for example `VERSION_MISMATCH`).
4. **Branch changes.** The daemon never adds commits to a release branch. If the branch tip no longer equals `base_sha`
   at step 3 (someone pushed despite protection), the daemon raises an alert, tags `base_sha` itself (which is on the
   branch), and records the discrepancy in the tag message.
5. **Immutability.** The daemon never force-pushes, moves, re-creates, or deletes a tag or a release branch. If the tag
   name already exists on `origin` at a different commit, the daemon raises an alert, records the release as
   `tag_conflict` in `sync_state`, and takes no further action. Nothing later depends on that tag. `release-verify`
   does not apply to `tag_conflict`, and the system has no recovery for it: the dead end is accepted for this
   experiment, and any cleanup is a manual operation by the operator outside jchaos. Branches of every release are left
   in place by the daemon. The operator may delete an abandoned release branch manually.

The recorded state of a release in `sync_state` (`release:<tag>`) is one of `missed`, `cut`, `verifying`, `tagged`,
`verification_failed`, or `tag_conflict`.

### 5.4.2 Version bump

A release reports the version of the tree it is cut from, and the version differs every month, so the tree must carry
the scheduled version **before** the release branch is cut. The version is set by a **daemon-made version-bump PR**
(trigger T13, no agent):

1. `release.version-bump-days` (default **1**) days before the date of the next unreleased schedule entry (00:00
   UTC), and only in production mode, the daemon reads `make/autoconf/version-numbers` at the `master` tip. If
   `DEFAULT_VERSION_UPDATE` equals the patch component of the scheduled version and `DEFAULT_VERSION_DATE` equals the
   schedule date, nothing is done (this is the case for the first release, 11.0.34 on 2027-01-19, in the seeded
   tree). Otherwise it creates `release-prep/<version>` from the `master` tip with **one deterministic commit** that
   sets exactly those two values (`Update version to <version>`, daemon identity, trailer `Assisted-by: IBM Bob`), pushes it, and opens
   a PR titled `Release prep: <version>`. No agent is involved, and no candidate or issue exists for it. Its branch and
   PR number are recorded in `sync_state` under the separate key `release_bump:<tag>` (so the `release:<tag>` record that T9 tests for does not exist yet), and its marker is
   `<!-- jchaos:v1 {"release":"<tag>"} -->`. The feature and interim components of the schedule version must equal
   `DEFAULT_VERSION_FEATURE` (11) and `DEFAULT_VERSION_INTERIM` (0), or startup fails.
2. The PR goes through the normal pipeline of [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate):
   strict CI (G3, G4), G2, G5 and the merge train, with G1 replaced by a daemon check of the exact diff. It is exempt
   from `limits.max-open-prs`, and it has the **top priority on the merge train**, ahead of `cpu-security` PRs, so that it
   is the next PR brought up to date and merged as soon as the PR currently being merged is done. A conflict (which only another change to the same two lines can cause) closes the PR, and
   the daemon opens `release-prep/<version>-2` from the new tip, never force-pushing.
3. If the bump has not merged when the release becomes due (T9), the release branch is cut anyway and the release job
   fails verification with `VERSION_MISMATCH` (the failure issue says so). The operator merges the bump or fixes the
   tree, creates a new release branch, and runs `jchaosctl release-verify <tag> <branch>` ([section 5.4](#54-release-and-tagging)).
4. `jchaosctl doctor` checks that `make/autoconf/version-numbers` exists on `master`, that the version values parse,
   and that they are consistent with the first unreleased schedule entry. This is the one-time seed check for the
   `master` content. The format of the first line of `java -version` and the assumption that only these two values change between releases are first checked on the real tree by the first scheduled release ([`runbook.md`](../runbook.md) section 9).
