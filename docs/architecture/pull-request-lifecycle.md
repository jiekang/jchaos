[← Architecture overview](../architecture.md)

# 8. Pull Request Lifecycle

## 8.1 State machine

```mermaid
stateDiagram-v2
    [*] --> DISCOVERED
    DISCOVERED --> EXCLUDED: triage EXCLUDE
    DISCOVERED --> QUEUED: triage ACCEPT (production)
    DISCOVERED --> STAGED: triage ACCEPT (stage mode)
    DISCOVERED --> FAILED: triage attempts exhausted
    DISCOVERED --> BLOCKED: triage ACCEPT with unmerged prerequisites (production)
    STAGED --> QUEUED: promotion to production
    STAGED --> BLOCKED: promotion, prerequisites not merged
    BLOCKED --> QUEUED: all prerequisites merged
    BLOCKED --> FAILED: prerequisite failed, cycle, or depth over 5
    AUTHORING --> BLOCKED: CANNOT_BACKPORT with prerequisites
    FIXING --> BLOCKED: CANNOT_BACKPORT with prerequisites (PR closed)
    QUEUED --> AUTHORING: author job starts
    AUTHORING --> PR_OPEN: result READY, daemon pushes and opens PR
    AUTHORING --> FAILED: attempts exhausted or CANNOT_BACKPORT
    PR_OPEN --> REVIEWING: review job (new head SHA)
    REVIEWING --> FIXING: REQUEST_CHANGES, conflicting drift, or CI failure
    FIXING --> PR_OPEN: new commits pushed
    REVIEWING --> MERGING: APPROVE and gate passes (G4 met by CI or by a CI waiver)
    REVIEWING --> REVIEWING: ci-assess job on an approved PR with failed tests (T15), waiver granted or refused
    MERGING --> MERGED
    REVIEWING --> CLOSED: REJECT, fix ceiling, or stale
    REVIEWING --> FAILED: CI unavailable and no retrigger left (T14)
    FIXING --> CLOSED: fix ceiling reached, REJECT, or stale
    FIXING --> FAILED: CANNOT_BACKPORT without prerequisites
    MERGED --> [*]
    EXCLUDED --> [*]
    FAILED --> [*]
    CLOSED --> [*]
```

All of `MERGED`, `EXCLUDED`, `FAILED`, and `CLOSED` are terminal. Nothing reopens them. Note that `MERGING` is a logical / transient state in the PR state machine; the merge train transitions candidates directly from `REVIEWING` to `MERGED` upon successful squash merge.

## 8.2 Opening a PR

When an `author` job returns `READY`, the daemon:

1. Harvests the agent's commits through an intake repository ([section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent):
   the daemon never runs git in the worktree), verifies there that the tip of the delivered bundle equals `head_sha` and
   descends from `base_sha`, and that the commits touch only the expected paths (no `.github/` files, so the CI gate
   cannot be altered; no files outside the repository; no credential-looking content). A bundle that is missing,
   oversized, corrupt, or does not match is an invalid result.
2. Fetches the verified commits into the mirror and pushes `backport/JDK-<id>-<slug>` from there using the GitHub Gateway. The push starts the CI run that serves as the build and
   test gate (section 8.3), in parallel with the review.
3. Opens a PR against `master`: title `Backport JDK-<id>: <summary>`, body with upstream commit link, JBS link,
   adaptation notes from `result.json`, and the machine-readable marker. Commits on the branch use the daemon identity
   (`jchaos <jchaos@users.noreply.github.com>` in PAT mode, `<slug>[bot] <<id>+<slug>[bot]@users.noreply.github.com>` in
   App mode, [section 9](workspaces-and-git.md#9-workspaces-and-git-handling)) and carry the trailer `Assisted-by: IBM Bob`.
4. Links the PR to the candidate issue, and sets `status:pr-open`.

## 8.3 Review and the Merge Gate

Review has two independent layers. The reviewer agent supplies judgement, and the daemon supplies proof.

**Reviewer agent** (`review` job): compares the diff to the upstream commit for semantic fidelity, checks JDK 11
API compatibility, and returns a verdict with findings. It ignores commit message formatting (the daemon builds the final
squash commit message) and may exit early on `REQUEST_CHANGES` without running the full test suite to conserve turns
and cost. The daemon posts the findings as a PR review.

**Build and test gate (GitHub Actions).** The build and test gate is the repository's existing OpenJDK workflow
`OpenJDK GHA Sanity Checks` (`.github/workflows/main.yml` on `master`, which calls the reusable workflows `build-*.yml` and `test.yml`).
The daemon does not run builds or tests for PRs and adds no workflow of its own.

* **Trigger**: the workflow runs on `push` to every branch except `master` and `pr/*` (`branches-ignore: [master, pr/*]`). Each push of a `backport/*`
  branch therefore starts a run automatically, and so do the push of a `release/*` branch ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging))
  and of a `release-prep/*` branch ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)). Pushes to `master` (including the daemon's squash merges) and tag pushes
  start **no** run. This is acceptable because the gate is strict and the merge train guarantees that the tree that
  lands on `master` is exactly the tree that CI verified (G5). The
  workflow has no `pull_request` trigger, so the run is looked up by head SHA, not by PR. Its `concurrency` group
  (`build-${{ github.ref }}`) cancels a superseded run on the same ref, so only the run for the latest head SHA counts.
* **Scope**: build jobs for the selected platforms (linux-x64, linux-x86, the linux-x64 variants, cross-compile,
  macOS, Windows) and `jtreg` tier1 test jobs (`jdk/tier1` parts 1 to 3, `langtools/tier1`, `hs/tier1` groups) on the
  platforms that have test jobs. Platform selection is the workflow's own (`JDK_SUBMIT_PLATFORMS`); if strict CI becomes too flaky or costly, `JDK_SUBMIT_PLATFORMS` can be restricted via configuration without code changes. The `JDK_SUBMIT_FILTER`
  secret must be unset, otherwise only `submit/*` branches run.
* **Reading results**: during each watch cycle ([section 4.4](state-model.md#44-watch-cycle-every-60-s)) the Gateway lists workflow runs for the PR head SHA
  (`GET /repos/{r}/actions/runs?head_sha=...&event=push`, with ETag), then lists the jobs of the matching run. Results
  are recorded in the `ci_runs` table. The gate trusts only these GitHub-reported conclusions, never agent claims.
* **Build and test jobs**: the daemon classifies a job by the name GitHub reports for it. A job called from a reusable
  workflow is named `<caller name> / <job name>`, so the jobs of `main.yml` are named like `linux-x64 / build (debug)`
  and `macos-x64 / test (hs/tier1 serviceability)`. A **build job** is a job whose name is `build-*`, or whose job
  name (the part after ` / `, or the whole name if there is none) is `build` or starts with `build (`. A **test job**
  is the same with `test` and `test (`. Any other job (such as `Select platforms`) is neither: it is not assessed or
  waived, and G3 and G4 do not read it (a run whose only failed job is such a job passes G3 and G4, and T15 does not apply to it). The classification is `CiJobNames`; it never looks at the part before ` / `.
* **Failure evidence**: for a failed job the Gateway downloads the job log. It is written to the `fix` job directory as
  `ci-failure.log` and treated as untrusted data, since the agent has no GitHub access.

**Merge Gate** (daemon-side, deterministic). A PR is merged only if **all** conditions hold at the PR's *current* head SHA:

| Gate | Check |
|------|-------|
| G1 Reviewer verdict | Latest `review` job for this head SHA (or for a daemon-made sync commit, see the merge train below) returned `APPROVE`, with no `blocker` or `major` findings, and a `tests` object whose `status` is `pass`, or `skipped` with a reason in `summary` (never `fail`). The reviewer re-runs the `tests.targets` of the author's result and reports the evidence ([section 7.3](agent-containers.md#73-resultjson-contract)) |
| G2 Clean apply | The branch merges onto the current `master` tip with no conflict (the daemon tests this in a scratch worktree) |
| G3 Clean build | The `OpenJDK GHA Sanity Checks` run for this head SHA completed, and no build job failed (G3 fails on any failed, cancelled, or timed-out build job) |
| G4 Tier1 green | On that same run, every test job concluded `success`, **or** every failed test job is covered by a **CI waiver** for this head SHA and run ([section 8.3.1](#831-ci-assessment-and-the-ci-waiver)). There is **no baseline tolerance**: a failure that exists on `master` or elsewhere is not forgiven by the gate itself, only by a waiver. A waiver never covers a build job, so G3 is always strict. A release meets the same condition **without any waiver** ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)), so a tree that passed the gate can still fail the release for a CI reason (a waived flake that fails again, or environment drift) |
| G5 Freshness | The head SHA verified by G1 to G4 is still the PR head at merge time (checked immediately before merging) and already contains the current `master` tip |

There is no human gate: human labels, reviews, and comments on a PR are ignored.

If every gate holds, the Gateway **squash-merges** the PR into `master`, records `merge_commit`, closes the issue with
`status:merged`, and deletes the branch. The squash commit message is built by the daemon, never taken from the
agent or from the PR text:

```
<7-digit id>: <upstream commit subject>

Backport of <full upstream commit sha>
JBS: JDK-<7-digit id>

Assisted-by: IBM Bob
```

The commits on the PR branch are authored by the daemon identity: `jchaos <jchaos@users.noreply.github.com>` in PAT mode
and `<slug>[bot] <<id>+<slug>[bot]@users.noreply.github.com>` in App mode. PR branches opened before a switch keep their
earlier commits, and later fix commits use the identity of the mode in force when the fix job started. The squash commit on `master`
is created by GitHub through the REST API, and the system accepts whatever author GitHub records for it (probably the
PR opener). `Reviewed-by` lines are never added, and `.jcheck` is not
enforced. A gate that fails for a plausibly fixable reason triggers T8 or T7. A gate that cannot pass becomes a closure.

**CI failures and retriggering.** A failing CI job is never tolerated by the gate on its own. When the PR is
`review:approved` at this head and only test jobs failed, T15 first starts a `ci-assess` job that may grant a
waiver ([section 8.3.1](#831-ci-assessment-and-the-ci-waiver)). In every other case, and whenever no waiver is
granted, T8 starts a `fix` job with `ci-failure.log`, and
the fix agent first judges whether the failure is related to the PR. If it is, the agent fixes it as for any
feedback. If it is **unrelated** (a flaky test, an environment or runner problem), the agent returns the outcome
`CI_UNRELATED` with its evidence in `summary`, and the daemon **runs the failed jobs of the CI run again**
(`POST /actions/runs/{run_id}/rerun-failed-jobs`, which needs the Actions write permission of the token, [section 11](security-model.md#11-security-model)).
Only the failed jobs, and the jobs that depend on them, run again, not the whole run. The run keeps its id and the PR
head does not change, so G1 and the PR labels stay as they are and no re-review is needed. The daemon sets the recorded
run to `queued` (dropping its conclusion, failed jobs and waiver) and polls it again. Only if GitHub has no completed
run to re-run for the head (the run never started, is still in progress, is too old, or the token cannot write Actions)
does the daemon push an **empty commit** instead (message `Retrigger CI`, the daemon identity, parent equal to the PR
head), which starts a new run of every job. The empty commit is a daemon sync commit, so G1 carries over to it and no
re-review is needed. At most `limits.max-ci-retriggers` (default **2**)
retriggers per PR are made, whichever way (`candidates.ci_retriggers`, shared with T14). Once the retrigger limit is reached, `ci_retriggers_left` is 0, so any further `CI_UNRELATED` fix result is rejected as an invalid result (or closes the PR if the limit is reached), requiring the `fix` job to change code, or the ceiling of `limits.max-fix-attempts` closes the PR. Every `fix` job, including one that ends in
`CI_UNRELATED`, counts toward that ceiling. A re-run keeps the run id, so it is not assessed again by `ci-assess` (the
fingerprint `pr_number:head_sha:run_id` is the same), and a new failure of it goes to T8.

**CI unavailable (T14).** A run that never starts within `ci.start-timeout` of the push (no run for the head SHA is
listed), concludes `cancelled` or `timed_out`, or does not complete within `ci.timeout` is an
infrastructure fault, not a PR fault. T8 never fires for such a run, and a run cancelled by the superseding push of a
newer head belongs to the older head, which is not read. There is nothing for an agent to fix, so no `fix` job runs. For a
run that concluded `cancelled` or `timed_out`, the daemon runs the failed jobs again as above. For a run that never
started, or is still in progress after `ci.timeout` (GitHub only re-runs a completed run), it pushes the same
empty `Retrigger CI` commit (a sync commit, so G1 carries over). Either is counted against `limits.max-ci-retriggers`
together with the `CI_UNRELATED` retriggers, and the `ci.timeout` is counted again from the re-run. When none is left, the daemon closes the PR with a comment and the
candidate becomes `failed` with `failure_reason = "CI_UNAVAILABLE"`.

### 8.3.1 CI assessment and the CI waiver

An approved PR whose only CI problem is a failing test is the case where the gate is most likely to block a good
change for a bad reason (a flaky `jtreg` test, a runner fault, a failure that predates the PR). For that case, and
only that case, the daemon launches a second, independent agent, the **CI assessor** (`ci-assess` job, skill
`ci-failure-assessor`), to judge the merge gating test results. The agent supplies judgement and the daemon
supplies proof, as in the review ([section 8.3](#83-review-and-the-merge-gate)). The agent has no GitHub access and
cannot mark anything: it returns a verdict, and the **daemon** decides whether to grant a waiver.

```mermaid
flowchart TD
    CI["CI run for head SHA completes with failures"] --> Q{"Only test jobs failed,<br/>PR approved (G1) at this head,<br/>assessment budget left?"}
    Q -- "no" --> T8["T8: fix job (as before)"]
    Q -- "yes" --> A["T15: ci-assess job (read-only analysis)"]
    A --> V{"Daemon checks W1 to W6<br/>(outcome UNRELATED, HIGH confidence,<br/>every failed job covered, evidence verbatim)"}
    V -- "all hold" --> W["Waiver recorded for this head SHA and run,<br/>comment posted, label ci:safe-to-merge set"]
    V -- "any fails, RELATED,<br/>INCONCLUSIVE, or job failed" --> T8
    W --> G["G4 met by waiver, PR continues on the merge train"]
```

**Trigger (T15).** The CI run for the PR head has completed with `conclusion = failure`, **every** failed job is a
test job (a failed build job is never assessed and follows T8, and a cancelled, timed-out, or never-started
run follows T14), the latest `review` verdict for this head (or carried over to it) is
`APPROVE` (G1, the `review:approved` state), `ci.waiver.enabled` is `true`, and fewer than `limits.max-ci-assessments`
(default 3) `ci-assess` jobs have run for the PR. A PR that is not yet approved never reaches T15: its failure
goes to T8, and the reviewer and fixer deal with it. The version-bump PR has no G1, so it is never assessed.
While a `ci-assess` job for the head is queued or running, T8 does not fire for it. The PR simply waits, since G4 does not yet hold.

**Evidence given to the agent** (written by the daemon into the job directory, [section 14.3](data-formats.md#143-agent-job-input-and-result)). The job directory is writable by the agent, so
the daemon keeps its own private copy of `ci-failure.log` at `$JCHAOS_HOME/ci-evidence/<pr_number>-<head_sha>-<run_id>/ci-failure.log`
(directory 0700, file 0600, written by the watch cycle when T15 applies, [section 9](workspaces-and-git.md)), copies it into the job directory at launch, and checks W3 against the private copy only:

| File | Content | Trust |
|------|---------|-------|
| `ci-failure.log` | Log of every failed job, one section per job headed by the job name, each at most 200 KiB. A log within 200 KiB is kept whole. A longer log that holds failed jtreg tests (`TEST RESULT: Failed` or `Error`) becomes the list of the failed tests, the block of each (from its `TEST:` line, at most 16 KiB, the end kept), and the last 100 KiB of the log, with `[jchaos: ...]` marker lines between the parts. Any other longer log is cut to its last 200 KiB. The last 200 KiB alone often misses the one failed test among thousands of passed ones | Untrusted data |
| `ci-run.json` | Run id, head SHA, `base_sha`, and name and conclusion of **every** job of the run, as reported by GitHub | Daemon-written, GitHub-reported |
| `ci-history.json` | For each failed job name, the conclusion of the same-named job in the last `ci.history-runs` (default 10) completed runs of the workflow on **other** refs (other `backport/*` branches, `release-prep/*` and `release/*`) whose heads do not contain this PR's commits, with ref and head SHA. A job that also fails there, or that fails and passes on the same SHA, is strong evidence of an unrelated cause | Daemon-written, GitHub-reported |
| worktree at the PR head | The PR's source and the upstream commit, to see which code the failing tests exercise. The assessor builds and runs nothing (no ccache mount, no build) | Untrusted data |

**What the assessor decides.** For each failed job it records a verdict (`unrelated`, `related`, or `unknown`), a
category (`flaky-test`, `infrastructure`, `preexisting`, `unrelated-area`, or `caused-by-change`), a verbatim
`evidence` excerpt from the log, and a note. It asks whether the failing tests or the code they cover were
touched by the diff, whether the failure signature is environmental (timeouts, runner loss, network, resource
exhaustion), and whether the history shows the same failure on refs that do not contain the PR. Its overall
`outcome` is `UNRELATED` (every verdict is `unrelated`), `RELATED` (at least one verdict is `related`), or `INCONCLUSIVE`
(at least one verdict is `unknown` and none is `related`), with a `confidence` of `HIGH`, `MEDIUM`, or `LOW`
([section 7.3](agent-containers.md#73-resultjson-contract)). The `category` is informative: the daemon takes no decision from it.
`INCONCLUSIVE` is not a request for human help. It sends the PR down the normal T8 path.

**Waiver conditions (checked by the daemon, all must hold).**

| # | Condition |
|---|-----------|
| W1 | The `ci-assess` job `SUCCEEDED` and its `(pr_number, head_sha, run_id)` come from the daemon's own `job_started` event, never from files in the job directory ([section 7.5.4](agent-containers.md#754-implementation-notes-and-deviations-jchaossupervisor)) |
| W2 | `outcome` is `UNRELATED` and `confidence` is at least `ci.waiver.min-confidence` (default `HIGH`, the only level that qualifies by default) |
| W3 | `failures[]` covers **exactly** the failed jobs of `ci_runs.failed_jobs_json` (same set), every entry is `unrelated`, and each `evidence` excerpt appears verbatim (whitespace-normalised) in that job's section of the daemon's private copy of `ci-failure.log`, never the file in the job directory (a missing private copy refuses the waiver). An invented quotation refuses the waiver |
| W4 | At most `ci.waiver.max-failed-jobs` (default 3) jobs failed, and none of them is a build job |
| W5 | The head SHA is still the PR head and G1 still holds at it (G5 re-checks this at merge time) |
| W6 | The daemon runs in production mode and `ci.waiver.enabled` is `true` |

When W1 to W6 hold, the daemon, in this order (SQLite first, GitHub second, with an `intent` event before each
GitHub call, [section 3.4.5](daemon-design.md#345-supporting-requirements)): records the waiver on the `ci_runs` row of the
head (`waiver_job_id`, `waived_jobs_json`), writes `ci_waiver_granted`, posts one PR comment (key `ci-waiver:<head_sha>`) naming the
waived jobs, the categories, and the summary (text-sanitised, [section 11](security-model.md#11-security-model)), and sets the label
`ci:safe-to-merge` on the PR. **The label is a mirror**: the Merge Gate reads the SQLite record, never the label,
because human labels are ignored. If any condition fails, the daemon writes `ci_waiver_refused` with the failing
condition and T8 starts a `fix` job, which receives the assessment as untrusted feedback (`ci-assessment.md`). If the
`ci-assess` job itself fails after its attempts, nothing is lost: the failure is recorded as `ci_assess_unavailable`, the candidate
does **not** become `failed`, and T8 proceeds.

**Scope and limits of a waiver.**

* It applies to **one head SHA and one CI run**. Any new head (a `fix` commit, an `update-branch` commit, or a
  retrigger commit) starts a new CI run with no waiver, and the label is removed on any push. A waiver never carries
  over to a sync commit, unlike G1. A re-run of the failed jobs of a run drops the waiver of that run too.
* It covers test jobs only. A failed build job, a cancelled or timed-out run, and a run that never started are
  never waived.
* It does **not** change the release: the CI run of a release branch must be fully green, with no waiver and no
  assessment ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)).
* The assessment is advisory in one direction only. A `RELATED` or `INCONCLUSIVE` verdict, or a refused waiver, never
  closes a PR or fails a candidate. It leaves the PR to the existing `fix` path and its ceilings
  (`limits.max-fix-attempts`, `limits.max-ci-retriggers`). A `ci-assess` job does not count toward the fix ceiling.

### 8.3.2 Merge train and version-bump PRs

**Merge train.** Every merge advances the `master` tip, which invalidates the CI result of every other open PR (G5).
To avoid re-running full CI for every PR on every merge, the daemon merges **one PR at a time**. When a PR reaches
`APPROVE` (G1), it joins a queue ordered **version-bump PRs first** (below), then `cpu-security`, then oldest. Only the PR at the head of
the queue is brought up to date. When its head does not contain the current tip (T7) and merges cleanly, the
Gateway updates the branch with a merge commit (`PUT /repos/{r}/pulls/{n}/update-branch`), which pushes a new head SHA and
starts a new CI run. G1 carries over to that commit only if its parents are the reviewed head and a `master` tip
commit, or if it is a retrigger commit with the reviewed head as its only parent and an empty diff, so no re-review is
needed. A conflict creates a `fix` job instead. The merge train is **never paused for a
release**: a release is cut onto its own branch at a `master` commit and verified and tagged there ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)), so
merging continues while the release runs. The CI run of the release branch is itself the verification of the tagged
commit, and it applies the condition of G3 and G4 without any CI waiver. A CI waiver ([section 8.3.1](#831-ci-assessment-and-the-ci-waiver))
does not carry over to the `update-branch` commit, so a PR whose branch has to be updated gets a new CI run and, if tests fail again, a new assessment.

**Version-bump PRs.** The daemon-made PR of [section 5.4.2](jobs-and-scheduling.md#542-version-bump) (branch
`release-prep/<version>`) goes through the same train and the same G2 to G5. Its content is deterministic, so G1 is
replaced by a daemon check that the diff touches only `make/autoconf/version-numbers` and equals the expected two-line
change. No `review` job runs for it, and it does not count toward `limits.max-open-prs`. It has the **top priority on the
train**, ahead of `cpu-security` PRs: it needs no review, so as soon as it is open it is the next PR to be brought up to
date once the PR currently being merged has landed. While it is open and not yet mergeable (for example waiting for its
CI run), it **holds the train**: no other PR is brought up to date or merged until it has merged or been closed, so
backport PRs cannot starve it or move `master` under its CI run.

## 8.4 Terminal outcomes

Every PR must end up merged or closed. The daemon enforces this: a janitor pass, run once after each daily scan and once
at the end of the startup recovery pass ([section 3.4.3](daemon-design.md#343-recovery-pass)),
lists open `backport/*` PRs with no live job and no recent activity, and either schedules the next
action (review, fix, merge) or closes them with a reason comment.

**Issues close with their candidate.** When a candidate reaches any terminal state (`merged`, `excluded`, `closed`, or
`failed`), the daemon closes its issue after setting the final `status:*` label: as completed for `merged`,
and as not planned for the others. Open issues are therefore only in-flight work (including `staged` candidates in
stage mode).

**Branch retention.** The daemon deletes a `backport/*` branch in two cases only: after the PR is **merged**
(`finishMerged`, which the recovery pass repeats), and when a `CANNOT_BACKPORT` result with prerequisites makes the
candidate `blocked`, because the next `author` job must start on a fresh branch ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)).
The branch of a PR that the daemon or the janitor **closes** without merging (stale PR, closed outside the daemon, fix
ceiling or CI timeout reached, merge-drift conflict) or of a candidate that ends `failed` is **kept**. This is a
decision, not an omission: the branch holds the agent's commits and is the only record of what was attempted, so it
stays available for diagnosis and, with the workspace left behind for a failed job ([section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies)),
for a post-mortem. Branch names carry the bug id, so a kept branch never collides with another candidate, and the
daemon never force-pushes over one ([section 8.2](#82-opening-a-pr)). The cost is a few stale refs, which the operator
removes by hand (`git push origin --delete backport/<bug>-<slug>`) when the diagnosis is done.

**Exhausted jobs.** A `triage`, `author`, or `fix` job that exhausts `limits.max-attempts` makes its candidate `failed`
(with the job's failure reason in `candidates.failure_reason`) and closes its issue as not planned, as above. A `review` job that exhausts its attempts does **not**
fail the candidate: it stays `reviewing`, the same head SHA is not reviewed again, a new head SHA gets a new `review`,
and the operator can end the candidate with `jchaosctl cancel`
([section 5.3](jobs-and-scheduling.md#53-dispatch-rules)).
