[← Architecture overview](../architecture.md)

# 5. Jobs, Triggers, and Scheduling

## 5.1 Job kinds

| Kind | Runs in container | Skill | Input | Output (`result.json` and worktree) |
|------|-------------------|-------|-------|-------------------------------------|
| `triage` | yes, for **every** new candidate (there is no deterministic filter) | `triage-patch` | Upstream commit(s) (from `openjdk/jdk`, [section 5.1.1](#511-several-upstream-commits-for-one-bug)). The agent fetches JBS itself | Verdict `ACCEPT` / `EXCLUDE`, `security` flag, rationale, optional `prerequisites`, suggested test targets |
| `author` | yes | `backport-author` | Candidate, fresh worktree on the `master` tip | Local branch `backport/JDK-<id>-<slug>` with commits, adaptation notes, build and test summary. `CANNOT_BACKPORT` may carry `prerequisites` ([section 5.3.1](#531-prerequisite-sequencing-and-cascading-failures)) |
| `review` | yes | `backport-reviewer` | PR head SHA, upstream commit(s) | Verdict `APPROVE` / `REQUEST_CHANGES` / `REJECT`, findings list, test evidence (the re-run `tests.targets`) |
| `fix` | yes | `backport-author` (fix mode) | PR branch, outstanding feedback or conflict | Additional commits on the existing PR branch and response notes (`READY`), `CANNOT_BACKPORT`, or `CI_UNRELATED` when a CI failure is not caused by the PR ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) |
| `release` | yes | none (deterministic script `chaos/scripts/release.sh`, no agent) | Scheduled release tag whose date is due ([section 5.4.1](#541-release-schedule)), detached worktree at the head of the release branch `release/<tag>-<short-sha>` (equal to `base_sha`, the `master` tip when the branch was cut) | No `result.json`. The exit code (0 pass, non-zero fail) and `/job/release.log` of the `make images` and version-string check. The daemon records the outcome, and the annotated release tag is created only if the verification succeeds ([section 5.4](#54-release-and-tagging)). |

Daily ingestion, GitHub synchronisation, gate evaluation, pushes, merges, and tagging are **daemon-side deterministic
code**, not agent jobs. The PR build and test gate is not a job at all: it is run by GitHub Actions and read back by the
Merge Gate ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). Agents are used only where judgement or code adaptation is needed.

### 5.1.1 Several upstream commits for one bug

A candidate is one bug (`candidates.bug_id`), but a bug can have more than one commit on `openjdk/jdk` (for example a
change that was split into parts). Whenever the daemon writes `job.json` for a `triage`, `author`, `review`, or `fix`
job, it lists **all** commits on the upstream mainline of the mirror whose subject starts with `<7-digit id>:`, oldest
first (`git log --reverse --grep='^<id>:'` on the upstream ref), in `upstream_commits`. `upstream_commit` is the first
of them and is the one stored in `candidates`. The author backports them in order as one PR, and the reviewer
compares against all of them. A commit with that bug ID that appears upstream after the PR was opened is not added to
it: it is recorded as an `events` row of type `duplicate_bug_commit` and counted in the daily summary.

## 5.2 Trigger table

The watcher ([section 4.4](state-model.md#44-watch-cycle-every-60-s)) inserts a job when, and only when, one of these conditions is newly true.
`trigger_fingerprint` is the value that makes the condition idempotent. In stage mode ([section 3.5](daemon-design.md#35-operating-modes))
only T1 and T10 apply, and a candidate that would trigger T2 is held as `staged` instead. In production mode the
watcher reacts to no human input: labels and comments on candidates and PRs are ignored, and only system-owned state
and the operator kill switches count. (T3 and T6, which reacted to human retry labels and human review comments, no
longer exist, and their numbers are not reused.)

| # | Observed change | Job | Fingerprint |
|---|-----------------|-----|-------------|
| T1 | New candidate (every commit, no filter) | `triage` | `bug_id + upstream_commit` |
| T2 | Candidate's triage verdict is `ACCEPT` (or, after promotion, a `staged` candidate is released), it has no branch or PR, and **all of its prerequisites are `merged`** (a `blocked` candidate qualifies when its last prerequisite becomes `merged`) | `author` | `bug_id + attempt + prerequisite_epoch` |
| T4 | PR opened by the daemon and not yet reviewed at its current head SHA. A new head that is only a daemon sync commit (a `master` merge commit made by `update-branch` or a `fix` conflict merge whose first parent is the reviewed head) is **not** re-reviewed, and G1 carries over to it (see the merge train in [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) | `review` | `pr_number + head_sha` |
| T5 | Reviewer verdict `REQUEST_CHANGES` | `fix` | `pr_number + review_id` |
| T7 | The PR at the head of the merge train does not contain the current `master` tip (base drift) | Clean merge: no job, the daemon updates the branch. Conflict: `fix` | `pr_number + base_sha` |
| T8 | The CI run for the PR head completes with any failed `build-*` or `test-*` job (G3 or G4, with no baseline tolerance) | `fix` (with `ci-failure.log`). If the agent returns `CI_UNRELATED`, the daemon pushes an empty retrigger commit, at most twice per PR | `pr_number + head_sha` |
| T9 | A date in the release schedule is due and its release is not yet recorded ([section 5.4.1](#541-release-schedule)) | `release` (the daemon first cuts the release branch, and the merge train keeps running) | `release_tag + base_sha` |
| T13 | `release.version-bump-days` before a scheduled release date, the `master` tree does not yet carry that release's version ([section 5.4.2](#542-version-bump)) | no job (the daemon opens the version-bump PR) | `release_tag` |
| T10 | **Stage mode only**: `backport-skip` added (cancel the candidate), or `backport-accept` added to an `excluded` candidate (set its verdict to `ACCEPT`, status `staged`) | cancel all non-terminal jobs for the bug, or none | n/a |
| T11 | Reviewer verdict `APPROVE` | no job (records G1 and queues the PR on the merge train, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) | n/a |
| T12 | Gates G1 to G5 all hold | no job (daemon merges, [section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) | n/a |

A `fix` job has a ceiling of **3 attempts per PR** (`limits.max-fix-attempts`, counting every `fix` job including those
that end in `CI_UNRELATED`). A PR that exhausts them, receives a `REJECT`, or sits without
progress for 14 days is closed by the daemon with a comment explaining why, and its candidate becomes `failed`.
`failed` is final: nothing in production mode reopens it.

## 5.3 Dispatch rules

The Dispatcher evaluates the queue every supervisor tick.

1. **Pause and mode**: if paused, start nothing. In stage mode ([section 3.5](daemon-design.md#35-operating-modes)), start only `triage` jobs.
2. **Concurrency cap**: at most `limits.max-containers` (default **3**) running. One slot is reserved for `review` and `fix`
   so that open PRs are never starved by a flood of new `author` jobs. At most `limits.max-triage-containers` (default
   **2**) of the slots may run `triage` jobs, so a large triage backlog (such as after the first scan) cannot starve authoring.
3. **Per-bug exclusivity**: at most one non-terminal job per bug.
4. **Priority order**: `cpu-security` items, then `fix`, then `review`, then `triage`, then `author` by oldest
   discovery. This keeps work already in flight moving before new work is started.
5. **Backoff and attempt accounting**: a failed job (`FAILED` state due to workload/agent crash, OOM, timeout, reaching the Bob turn or cost limit, or invalid result, see [section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies)) increments its `attempt` counter and requeues with exponential delay (5 min, 30 min, 3 h) up to `limits.max-attempts` (default 3). Infrastructure faults (`LOST` / `INTERRUPTED`, and Bob authentication or API outage errors) do not increment `attempt`. `LOST` / `INTERRUPTED` requeue with zero delay as soon as the system recovers, and a Bob authentication or outage error pauses the dispatcher for 15 minutes first (after 3 consecutive occurrences the daemon also raises an alert, [section 12](observability.md#12-observability)). A `triage`, `author`, or `fix` job that exhausts its attempts makes the candidate `failed`, which is final. The same holds for an `author` or `fix` result of `CANNOT_BACKPORT` **without** `prerequisites`. A `CANNOT_BACKPORT` **with** `prerequisites` makes the candidate `blocked` instead ([section 5.3.1](#531-prerequisite-sequencing-and-cascading-failures)) and consumes no attempt.
6. **Open-PR ceiling**: at most `limits.max-open-prs` (default **15**) open backport PRs. When reached, new `author` jobs
   wait, except `cpu-security` ones. `review` and `fix` jobs are unaffected, so existing PRs can always
   reach a terminal state. There is **no daily cap** on author jobs: the concurrency cap and this ceiling are the only
   throttles, and the ceiling bounds reviewer load and merge-conflict churn.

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
* **Cascading Failure**: If any prerequisite of a candidate transitions to a terminal failed state (`failed`, `excluded`, `closed`, or `skipped`), the dependent candidate immediately transitions to `failed` with `failure_reason = "PREREQUISITE_FAILED (<prerequisite-bug-id>)"`, and any active jobs for it are cancelled. This failure cascades recursively to all dependent candidates.
* **Auto-Discovery**: A prerequisite that is neither tracked in `candidates` nor present on `master` becomes a new candidate with status `discovered` (its `upstream_commit` is the verified commit above, regardless of `scan.since`), which triggers a `triage` job (T1). Its issue is created like any other.
* **Depth and cycles**: The chain of prerequisites of one candidate is limited to **depth 5**. Adding an edge that would exceed it, or that would close a cycle (the prerequisite already depends, directly or transitively, on the dependent), makes the dependent candidate `failed` with `failure_reason = "PREREQUISITE_DEPTH"` or `"PREREQUISITE_CYCLE"`.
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
candidate. The schedule is the list `release.schedule` ([section 10.1](configuration-and-operations.md#101-chaosproperties-defaults)),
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
change it ([section 10.1](configuration-and-operations.md#101-chaosproperties-defaults)).

**When a release is due (T9).** An entry is *due* from 00:00 host local time on its date. T9 fires in the first watch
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
     workflow runs on every branch except `master` and `pr/*`. The Gateway finds it by `head_sha=base_sha` **and**
     `head_branch` equal to the release branch and records
     the run in `sync_state`. For a release, the conclusion of every build and test job must be `success`, which is
     exactly the condition of Merge Gate G3 and G4, with no tolerance. A run that does not complete within `ci.timeout` is recorded as `timed_out` (a verification failure).
   * **Release job.** The container runs `chaos/scripts/release.sh` on a detached worktree at the release branch head
     (`configure`, `make images`, and a check that `java -version` reports the scheduled version, which also requires `DEFAULT_VERSION_UPDATE` and
     `DEFAULT_VERSION_DATE` in `make/autoconf/version-numbers` to match, [section 5.4.2](#542-version-bump)). No agent is involved, so `BOB_API_KEY` is not passed to
     this container. A failed release job follows the normal attempt policy ([section 5.3](#53-dispatch-rules)) and
     reruns on the same release branch and the same `base_sha`. Once its attempts are exhausted, the failure is recorded.
3. **Tag, ONLY if verification succeeds.** When the release job has reached a terminal state and the CI run has completed:
   * **Success Case**: If the release job succeeds (exit code 0) AND the CI run succeeds (all build and test jobs conclude `success`), the daemon writes an `intent` event and creates the annotated tag (`jdk-<version>-ga` from the schedule, with `repo.tag-prefix` if set) on the release branch tip. The tag message records the version and scheduled date, the release branch, the `base_sha`, the previous release tag (if any), the backports merged since the previous release (candidates whose `merge_commit` is reachable from `base_sha` but not from the previous release's `base_sha`; the first 50, then "and N more"), and the successful verification summary. The daemon pushes the tag to `origin`, records it as `tagged` in `sync_state`, and creates a `[chaos] Release <tag>` report issue. The scheduled release is considered done.
   * **Failure Case**: If either verification fails (the release job fails after attempts are exhausted, or any CI job fails, or CI times out), the daemon **MUST NOT** create the release tag. It writes a `verification_failed` event, leaves the release branch in place, raises an operator alert, and creates a detailed `[chaos] Release Failure <tag>` issue holding the build logs and test errors. The release state is set to `verification_failed` in `sync_state`.
   * **Recovery and Retry (human)**: The system has **no automated repair** of a failed release. Because the Merge Gate applies the same strict CI condition as the release, a failure here normally means a flaky test, environment drift on the runners, a missing version bump, or a broken seed state, not a bad backport. A **human operator** resolves it and puts the fix on `master`: by direct push with the owner's ruleset bypass, or by merging a PR by hand. This is the **only** documented exception to "only the daemon writes `master`", and it happens outside the daemon. The daemon's Gateway never pushes to `master`. Once the fix is on `master`, the operator runs `chaosctl release-retry <tag>`. This causes the daemon to cut a NEW release branch `release/<tag>-<new-short-sha>` at the updated `master` tip (new `base_sha`), reset the attempt counter, and run verification again. This repeats until the JDK compiles and runs cleanly, ensuring that any published release tag is fully functional. A later scheduled release is independent of an earlier one that is still `verification_failed`. The failure issue names the failing CI jobs or the `release.sh` step and its reason code (for example `VERSION_MISMATCH`).
4. **Branch changes.** The daemon never adds commits to a release branch. If the branch tip no longer equals `base_sha`
   at step 3 (someone pushed despite protection), the daemon raises an alert, tags `base_sha` itself (which is on the
   branch), and records the discrepancy in the tag message.
5. **Immutability.** The daemon never force-pushes, moves, re-creates, or deletes a tag or a release branch. If the tag
   name already exists on `origin` at a different commit, the daemon raises an alert, records the release as
   `tag_conflict` in `sync_state`, and takes no further action. Nothing later depends on that tag, so no one needs to
   act. Branches of every release are left in place.

The recorded state of a release in `sync_state` (`release:<tag>`) is one of `missed`, `cut`, `verifying`, `tagged`,
`verification_failed`, or `tag_conflict`.

### 5.4.2 Version bump

A release reports the version of the tree it is cut from, and the version differs every month, so the tree must carry
the scheduled version **before** the release branch is cut. The version is set by a **daemon-made version-bump PR**
(trigger T13, no agent):

1. `release.version-bump-days` (default **3**) days before the date of the next unreleased schedule entry (00:00 host
   local time), and only in production mode, the daemon reads `make/autoconf/version-numbers` at the `master` tip. If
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
   from `limits.max-open-prs`. A conflict (which only another change to the same two lines can cause) closes the PR, and
   the daemon opens `release-prep/<version>-2` from the new tip, never force-pushing.
3. If the bump has not merged when the release becomes due (T9), the release branch is cut anyway and the release job
   fails verification with `VERSION_MISMATCH` (the failure issue says so). The operator merges the bump or fixes the
   tree and runs `chaosctl release-retry <tag>` ([section 5.4](#54-release-and-tagging)).
4. `chaosctl doctor` checks that `make/autoconf/version-numbers` exists on `master`, that the version values parse,
   and that they are consistent with the first unreleased schedule entry. This is the one-time seed check for the
   `master` content ([`plan.md`](../plan.md)).
