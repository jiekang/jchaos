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
    REVIEWING --> MERGING: APPROVE and gate passes
    MERGING --> MERGED
    REVIEWING --> CLOSED: REJECT, fix ceiling, or stale
    REVIEWING --> FAILED: CI unavailable and no retrigger left (T14)
    FIXING --> CLOSED: fix ceiling reached or CANNOT_BACKPORT
    MERGED --> [*]
    EXCLUDED --> [*]
    FAILED --> [*]
    CLOSED --> [*]
```

All of `MERGED`, `EXCLUDED`, `FAILED`, and `CLOSED` are terminal. Nothing reopens them.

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
   adaptation notes from `result.json`, and the machine-readable marker. Commits on the branch use the identity
   `jchaos <jchaos@users.noreply.github.com>` and carry the trailer `Assisted-by: IBM Bob`.
4. Links the PR to the candidate issue, and sets `status:pr-open`.

## 8.3 Review and the Merge Gate

Review has two independent layers. The reviewer agent supplies judgement, and the daemon supplies proof.

**Reviewer agent** (`review` job): compares the diff to the upstream commit for semantic fidelity, checks JDK 11
API compatibility, and returns a verdict with findings. The daemon posts the findings as a PR review.

**Build and test gate (GitHub Actions).** The build and test gate is the repository's existing OpenJDK workflow
`OpenJDK GHA Sanity Checks` ([`main.yml`](../../../.github/workflows/main.yml), which calls `build-*.yml` and `test.yml`).
The daemon does not run builds or tests for PRs and adds no workflow of its own.

* **Trigger**: the workflow runs on `push` to every branch except `master` and `pr/*`. Each push of a `backport/*`
  branch therefore starts a run automatically, and so do the push of a `release/*` branch ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging))
  and of a `release-prep/*` branch ([section 5.4.2](jobs-and-scheduling.md#542-version-bump)). Pushes to `master` (including the daemon's squash merges) and tag pushes
  start **no** run. This is acceptable because the gate is strict and the merge train guarantees that the tree that
  lands on `master` is exactly the tree that CI verified (G5). The
  workflow has no `pull_request` trigger, so the run is looked up by head SHA, not by PR. Its `concurrency` group cancels
  a superseded run on the same ref, so only the run for the latest head SHA counts.
* **Scope**: build jobs for the selected platforms (linux-x64, linux-x86, the linux-x64 variants, cross-compile,
  macOS, Windows) and `jtreg` tier1 test jobs (`jdk/tier1` parts 1 to 3, `langtools/tier1`, `hs/tier1` groups) on the
  platforms that have test jobs. Platform selection is the workflow's own (`JDK_SUBMIT_PLATFORMS`). The `JDK_SUBMIT_FILTER`
  secret must be unset, otherwise only `submit/*` branches run.
* **Reading results**: during each watch cycle ([section 4.4](state-model.md#44-watch-cycle-every-60-s)) the Gateway lists workflow runs for the PR head SHA
  (`GET /repos/{r}/actions/runs?head_sha=...&event=push`, with ETag), then lists the jobs of the matching run. Results
  are recorded in the `ci_runs` table. The gate trusts only these GitHub-reported conclusions, never agent claims.
* **Failure evidence**: for a failed job the Gateway downloads the job log. It is written to the `fix` job directory as
  `ci-failure.log` and treated as untrusted data, since the agent has no GitHub access.

**Merge Gate** (daemon-side, deterministic). A PR is merged only if **all** conditions hold at the PR's *current* head SHA:

| Gate | Check |
|------|-------|
| G1 Reviewer verdict | Latest `review` job for this head SHA (or for a daemon-made sync commit, see the merge train below) returned `APPROVE`, with no `blocker` or `major` findings, and a `tests` object whose `status` is `pass`, or `skipped` with a reason in `summary` (never `fail`). The reviewer re-runs the `tests.targets` of the author's result and reports the evidence ([section 7.3](agent-containers.md#73-resultjson-contract)) |
| G2 Clean apply | The branch merges onto the current `master` tip with no conflict (the daemon tests this in a scratch worktree) |
| G3 Clean build | The `OpenJDK GHA Sanity Checks` run for this head SHA completed, and every `build-*` job concluded `success` |
| G4 Tier1 green | On that same run, every `test-*` job concluded `success`. There is **no baseline tolerance**: G3 and G4 are exactly the CI condition that a release must meet ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)), so a tree that passed the gate cannot fail the release for a CI reason, apart from flakes and environment drift |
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

The commits on the PR branch are authored by `jchaos <jchaos@users.noreply.github.com>`. The squash commit on `master`
is created by GitHub through the REST API, and the system accepts whatever author GitHub records for it (probably the
PR opener). `Reviewed-by` lines are never added, and `.jcheck` is not
enforced. A gate that fails for a plausibly fixable reason triggers T8 or T7. A gate that cannot pass becomes a closure.

**CI failures and retriggering.** A failing CI job is never tolerated. T8 starts a `fix` job with `ci-failure.log`, and
the fix agent first judges whether the failure is related to the PR. If it is, the agent fixes it as for any
feedback. If it is **unrelated** (a flaky test, an environment or runner problem), the agent returns the outcome
`CI_UNRELATED` with its evidence in `summary`, and the daemon pushes an **empty commit** (message `Retrigger CI`, the
daemon identity, parent equal to the PR head) to the PR branch, which starts a new run. The empty commit is a daemon
sync commit, so G1 carries over to it and no re-review is needed. At most `limits.max-ci-retriggers` (default **2**)
retriggers per PR are made (`candidates.ci_retriggers`, shared with T14). A further `CI_UNRELATED` is treated like a related failure, so the `fix` job must change
code, or the ceiling of `limits.max-fix-attempts` closes the PR. Every `fix` job, including one that ends in
`CI_UNRELATED`, counts toward that ceiling.

**CI unavailable (T14).** A run that never starts within `ci.start-timeout` of the push (no run for the head SHA is
listed), is cancelled by anything other than the superseding push of a newer head, or exceeds `ci.timeout` is an
infrastructure fault, not a PR fault. It has no failed job and no log, so no `fix` job runs. The daemon pushes the same
empty `Retrigger CI` commit as above (a sync commit, so G1 carries over), counted against `limits.max-ci-retriggers`
together with the `CI_UNRELATED` retriggers. When none is left, the daemon closes the PR with a comment and the
candidate becomes `failed` with `failure_reason = "CI_UNAVAILABLE"`.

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
commit, and it applies the same strict condition as G3 and G4.

**Version-bump PRs.** The daemon-made PR of [section 5.4.2](jobs-and-scheduling.md#542-version-bump) (branch
`release-prep/<version>`) goes through the same train and the same G2 to G5. Its content is deterministic, so G1 is
replaced by a daemon check that the diff touches only `make/autoconf/version-numbers` and equals the expected two-line
change. No `review` job runs for it, and it does not count toward `limits.max-open-prs`. It has the **top priority on the
train**, ahead of `cpu-security` PRs: it needs no review, so as soon as it is open it is the next PR to be brought up to
date once the PR currently being merged has landed.

## 8.4 Terminal outcomes

Every PR must end up merged or closed. The daemon enforces this: a janitor pass, run once after each daily scan and once
at the end of the startup recovery pass ([section 3.4.3](daemon-design.md#343-recovery-pass)),
lists open `backport/*` PRs with no live job and no recent activity, and either schedules the next
action (review, fix, merge) or closes them with a reason comment.

**Issues close with their candidate.** When a candidate reaches any terminal state (`merged`, `excluded`, `closed`, or
`failed`), the daemon closes its issue after setting the final `status:*` label: as completed for `merged`,
and as not planned for the others. Open issues are therefore only in-flight work (including `staged` candidates in
stage mode).
