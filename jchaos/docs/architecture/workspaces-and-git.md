[← Architecture overview](../architecture.md)

# 9. Workspaces and Git Handling

One persistent **bare mirror** on the host holds the `origin` (`jiekang/jchaos`) and upstream remotes. Each task gets a **reference clone workspace** (`worktrees/<job_id>/`, using `objects/info/alternates` to the mirror, [section 9.2](#92-implementation-decisions-and-deviations))
bind-mounted into its container, with a **shared ccache volume**. Work is based on the base branch of `origin` (`repo.base-branch`, default **`master`**), which holds
the JDK 11 tree. The `jchaos` branch holds only the jchaos system ([section 2.1](../architecture.md#21-branch-model)) and is never used as a
worktree base.

```
$JCHAOS_HOME/
├── jchaos.properties
├── app/                     # Quarkus fast-jar of jchaosd and jchaosctl
├── state.db                 # SQLite (WAL)
├── jchaosd.lock
├── PAUSE                    # optional, pauses dispatching (operator kill switch)
├── commands/                # JSON command files written by jchaosctl, consumed by the daemon
├── mirror.git/              # persistent bare repo: origin (jiekang/jchaos), upstream-jdk (openjdk/jdk)
├── worktrees/<job_id>/      # per-job reference clone workspace, bind-mounted into the container (UNTRUSTED, see the trust boundary below)
├── intake/<job_id>.git/     # daemon-owned bare repository that receives the agent's commits (author and fix jobs)
├── jobs/<job_id>/           # job.json, result.json, result.bundle, agent.log, bob.jsonl, build.log, jtreg.log, release.log (UNTRUSTED output)
├── ci-evidence/<pr>-<sha>-<run_id>/  # daemon-private ci-failure.log for the CI waiver check (0700, file 0600, never mounted)
├── ccache/                  # shared compiler cache volume
├── backups/                 # daily state.db copies (7 kept)
└── logs/                    # daemon JSON logs, daily files; files older than 90 days are removed (observability.md)
```

* The daemon refreshes `mirror.git` before creating each worktree (`git worktree add` from the up-to-date
  `origin/master` ref), so the author always starts from the current `master` tip.
* Worktrees for `fix`, `review`, and `ci-assess` jobs are created from the PR branch tip. A `release` job's worktree is created
  detached at the head of its `release/*` branch, which is the exact `master` commit (`base_sha`) that is to be tagged.
  Because that commit is pinned by the branch, the `master` tip may advance while the release job runs.
* **Ref namespaces in the mirror.** `origin` heads are fetched normally (`master`, `backport/*`, `release-prep/*`, `release/*`, `jchaos`).
  The `openjdk/jdk` branches are fetched into `refs/remotes/upstream-jdk/`, and its tags are **never fetched**
  (`--no-tags`), so the daemon cannot push an upstream tag by accident and a release tag in `refs/tags/*` always means
  "created by this system on a release branch". `origin` tags are fetched into `refs/tags/*`.
* **Mirror lock.** One in-process lock serialises every operation that mutates `mirror.git`: `git fetch`,
  `git worktree add`, `git worktree prune`, `git fsck`, and the fetch of verified agent commits from an intake
  repository. Read-only commands (`git log`, `git show`, `git rev-list`) run without it. The daemon never runs
  `git worktree remove`, because it acts on a path recorded in agent-writable metadata (see the trust boundary below).
* **Release branches and tags.** The daemon creates `release/<tag>-<short-sha>` at `base_sha` and pushes it as a new ref.
  After a `verification_failed`, the operator creates a replacement `release/<tag>-*` branch themselves and registers it
  with `jchaosctl release-verify` ([section 5.4.1](jobs-and-scheduling.md#541-release-schedule)). The daemon fetches and
  uses it like any daemon-created release branch but never creates, moves, or deletes it.
  Once the release job and CI run are terminal and both succeeded, it creates an annotated tag in the mirror (the scheduled release tag, for example
  `jdk-11.0.34-ga`, [section 5.4.1](jobs-and-scheduling.md#541-release-schedule)) pointing at the release branch tip, and pushes it as a new ref ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). Neither the
  branch nor the tag is ever updated, moved, re-created, or deleted by the daemon. If the tag name already exists on
  `origin` pointing at a different commit, the daemon raises an alert and does nothing.
* Worktrees are deleted after a job reaches a terminal state, except failed jobs which keep their worktree and logs for `retention.failed-worktree` (default 3 days) for diagnosis. The daemon deletes `worktrees/<job_id>/` itself, at the path it recorded when it created it, without following symbolic links, and then runs `git worktree prune` on the mirror.
* **Job directories.** `jobs/<job_id>/` is kept for a `SUCCEEDED` job for `retention.job-logs` (default 14 days), counted from `finished_at`, and then deleted by the supervisor's retention sweep. The worktree and intake repository of a succeeded job are removed at once. A job that is retried (a failed attempt with attempts left, `LOST` or `INTERRUPTED`, or a Bob outage) loses its job directory: the next launch starts with an empty one, so only the last attempt's logs exist. The `events` keep the reasons of the earlier attempts (`failure_reason`, `exit_code`, up to 5 rejection errors). A job that ends `FAILED` keeps worktree, intake repository and job directory for `retention.failed-worktree`.
* **CI evidence copies.** `ci-evidence/<pr_number>-<head_sha>-<run_id>/ci-failure.log` is the daemon's own copy of the failed-job logs of a CI run (one section of at most 200 KiB per failed job, one directory per head SHA assessed). The watch cycle writes it (atomically, directory 0700, file 0600) when T15 applies, the launch of a `ci-assess` job copies it into `jobs/<job_id>/`, and waiver condition W3 ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)) reads only this copy, because the job directory is writable by the agent. It is never bind-mounted. The daemon deletes the directory when the PR is merged or closed, and the periodic retention sweep deletes every directory whose head SHA is no longer the PR head, whose PR is not open, or that is older than `retention.job-logs` (a backstop). Deletion is by recorded path, without following symbolic links.
* **Intake refs.** `refs/jchaos/intake/<job_id>` in `mirror.git` ([section 9.1](#91-trust-boundary-the-job-repository-belongs-to-the-agent) rule 2) exists only for a `SUCCEEDED` `author` or `fix` job, and it is the only anchor of the harvested commits between the harvest and the push (the push takes the commit from the mirror, and so does the re-push of the recovery pass); once the branch is pushed and fetched, `refs/remotes/origin/<branch>` is the source of truth. The ref is deleted **with the job directory**: the retention sweep deletes it before it deletes `jobs/<job_id>/` (after `retention.job-logs`), the disk guard deletes it whenever it prunes a job directory early, and a retry (`LOST` or `INTERRUPTED` requeue) or the failed-job sweep deletes the stale ref of an earlier, interrupted reap. So the ref and the `result.bundle` copy expire together. The push step may delete the ref earlier, after a verified push, but does not have to. The recovery pass also deletes every intake ref whose job row is missing or whose job is not `SUCCEEDED`.
* **Git identity.** Every commit made by an agent or by the daemon uses one identity, chosen by `jchaos.github.auth`.
  In PAT mode it is `jchaos <jchaos@users.noreply.github.com>`. In App mode it is
  `<slug>[bot] <<id>+<slug>[bot]@users.noreply.github.com>`, where `<slug>` is the App's slug and `<id>` the numeric user id
  of `<slug>[bot]`, both resolved once from GitHub (`GitIdentityProvider`) and validated before use.
  The agent gets it from the optional `git_identity` object of `job.json` (falling back to `jchaos` when absent) through
  `git -c user.name=... -c user.email=...` on its commands when git has no identity, and the
  daemon sets it through `GIT_AUTHOR_*` and `GIT_COMMITTER_*` environment variables for its own commits and tags. The
  intake check accepts only commits by the identity recorded for the job in its `JOB_STARTED` event (not by the one in
  `job.json` or `result.json`, and not by the current mode), so an agent cannot choose its own identity and a job that
  spans a mode switch is still verified against the identity it started with. The agent image must contain the skills
  that read `git_identity`: in App mode an older image fails at intake with `BAD_IDENTITY`.
* Only the daemon pushes to GitHub. Workspaces use reference clones whose `.git` directory lies inside the job's own directory (`worktrees/<job_id>/.git`) and whose objects come from the read-only mirror through `objects/info/alternates` ([section 9.2](#92-implementation-decisions-and-deviations)).
  A reference clone needs a mirror that is never pruned while a workspace can still use it: the daemon runs no automatic `gc`
  (`gc.auto=0` on every command) and prunes only as the last step of the disk guard (below).
* The `jchaos` branch is fetched into the mirror like any other `origin` head, but no worktree is created from it. The
  daemon, image, skills, and release script are built and deployed from it by a human operator ([section 10.2](configuration-and-operations.md#102-deployment)).
* After a crash or reboot the recovery pass repairs the mirror (stale locks, `git worktree prune`, `git fsck`, re-clone if corrupt)
  and recreates the worktrees of requeued jobs from scratch ([section 3.4.3](daemon-design.md#343-recovery-pass)).
* Disk guard: if free space falls below `limits.min-free-gb` (default 40) the Dispatcher stops starting jobs and the daemon
  garbage-collects the oldest finished worktrees and job directories of terminal jobs and prunes ccache to its size cap.
  Job directories of `SUCCEEDED` jobs go first, then those of `FAILED` jobs. The guard acts regardless of
  `retention.job-logs` and `retention.failed-worktree`. A worktree it removes takes the intake repository of the job with
  it, and a job directory it removes takes the intake ref with it (see "Intake refs" above). The one exception is the
  job directory (and intake ref) of a `SUCCEEDED` `author` or `fix` job whose candidate is still `authoring` or `fixing`
  with that job as its latest one, so the result is not processed yet: the guard keeps both, because they are the only
  anchor of the harvested commits until the push.
  **Mirror gc.** Deleting an intake ref only unanchors its objects. The daemon never prunes the mirror on its own; the
  last step of the disk guard and of `jchaosctl gc`, after the workspaces and job directories were pruned, runs
  `git gc --prune=30.days.ago` on `mirror.git` under the mirror lock, and only while no job is `RUNNING`. The 30 days are
  longer than `retention.job-logs` (14 days) and `retention.failed-worktree` (3 days), so no workspace, intake
  repository or recovery re-push loses an object it still needs.

## 9.1 Trust boundary: the job repository belongs to the agent

Everything an agent container can write is **untrusted input** to the daemon, from the moment the container starts and
for as long as the data exists: the contents of `worktrees/<job_id>/`, the git metadata inside it (the `.git` file or
directory and, for a git worktree, the admin directory `mirror.git/worktrees/<name>/`), and `jobs/<job_id>/`. This
matters because git runs programs that repository configuration names (`core.fsmonitor`, `core.hooksPath`,
`diff.external`, `core.pager`, filter and `textconv` drivers, `core.sshCommand`), and an agent that can write `config`,
`config.worktree`, `commondir`, `gitdir`, or a hook can make a git process of the daemon run its code. That process runs
as the service user and can reach `GITHUB_API_KEY`, so the claim of [section 11](security-model.md#11-security-model)
that an agent cannot push or modify issues would not hold. The rules below close this path.

1. **No git in agent-controlled directories.** The daemon never runs `git`, or any other program, with its working
   directory, `--git-dir`, `--work-tree`, `GIT_DIR`, or `GIT_WORK_TREE` inside the untrusted area, and never reads
   configuration, hooks, or metadata from it. That includes `git status`, `git rev-parse HEAD`, `git diff`,
   `git worktree remove`, and `git gc`.
2. **Commits travel as data, through an intake repository.** For `author` and `fix` jobs the entrypoint, after `bob`
   exits, runs `git bundle create /workspace/job/result.bundle <base_sha>..HEAD` inside the container ([section 7.2](agent-containers.md#72-container-contract)).
   The daemon treats the bundle as untrusted bytes:
   * it checks the size of the file against a fixed limit before reading it;
   * it creates `intake/<job_id>.git` with `git init --bare`, writes the configuration of that repository itself (no
     hooks, `transfer.fsckObjects`, `fetch.fsckObjects`, and an `objects/info/alternates` file that points to the
     mirror, so that the bundle's prerequisite objects resolve), and fetches the bundle into
     `refs/agent/head` of it;
   * it requires `refs/agent/head` to equal `result.json`'s `head_sha` and to descend from `base_sha`; a missing,
     oversized, corrupt, or mismatching bundle is an invalid result ([section 7.5](agent-containers.md#75-container-failure-modes-and-crash-recovery-policies));
   * every check of [section 8.2](pull-request-lifecycle.md#82-opening-a-pr) step 1 (changed paths, no `.github/`, no
     credential-looking content, identity) runs on the intake repository with plumbing (`diff-tree`, `diff
     --no-ext-diff --no-textconv`, `rev-list`, `cat-file`) and **without a checkout**, which also keeps the
     checkout-time git vulnerabilities (symbolic links, submodules, case-insensitive collisions) out of reach;
   * only after these checks does the daemon fetch the commits from the intake repository into `mirror.git`, under the
     mirror lock, and the Gateway pushes them from there.

   The intake repository is deleted with the job, and kept with a failed job for `retention.failed-worktree`. The ref
   that the fetch creates in the mirror is deleted later, with the job directory (see "Intake refs" in section 9).
   `triage`, `review`, `ci-assess`, and `release` jobs have no git harvest: the daemon reads only `result.json` (or `release.log`)
   and the exit code. The `release` container has no network and no secret, so there is nothing to harvest from it.
3. **Hardened git for every daemon-side call.** All `git` processes of the daemon are built by one factory in the
   `jchaos.git` package (`GitCommand`). It sets `GIT_CONFIG_GLOBAL=/dev/null`, `GIT_CONFIG_NOSYSTEM=1`,
   `GIT_TERMINAL_PROMPT=0`, no pager and no external diff or `textconv`; it passes `-c core.hooksPath=/dev/null`,
   `-c core.fsmonitor=false`, `-c protocol.allow=never`, and `--no-optional-locks`; and it enables a protocol only for the
   commands that need it (`protocol.https.allow=always` for the fetches from `origin` and `openjdk/jdk`,
   `protocol.file.allow=always` only for reading the daemon's own bundle and intake repository). The GitHub token is
   passed (as `GIT_CONFIG_*` variables) only to the commands that talk to `origin`. The `git` version must contain the
   2024 security fixes (2.45.1 or later); `jchaosctl doctor` and the startup check refuse an older one.
4. **Deleting.** The daemon removes `worktrees/<job_id>/`, `jobs/<job_id>/`, and `intake/<job_id>.git` by deleting the
   path it recorded when it created the directory, without following symbolic links, and then runs `git worktree prune`
   on the mirror. It never lets git decide what to delete from a path stored in agent-writable metadata.
5. **Nothing else is mounted.** Containers see only the paths of the table in [section 7.2](agent-containers.md#72-container-contract).
   `intake/`, `state.db`, `commands/`, `jchaos.properties`, and the daemon's logs are never mounted.

The worst a hostile agent can then do through git is deliver a bundle that fails these checks, which is a failed
attempt that consumes one of the job's attempts, or spoil its own worktree.

## 9.2 Implementation decisions and deviations

The text above describes the original design. The implementation (`jchaos.git.GitMirrorManager`) differs in the points
below; where this section and the text above disagree, this section is current.

1. **Workspaces are reference clones, not git worktrees** (decision of the project owner, after an experiment with rootless
   Podman showed that a real worktree cannot write objects when `mirror.git` is read-only). `worktrees/<job_id>/` is a
   repository of its own whose `objects/info/alternates` names `mirror.git/objects`, checked out detached at the base
   commit. The container gets `worktrees/<job_id>/` read-write at `/workspace/jdk` and `mirror.git/objects` **read-only at the
   same absolute path** (so the alternates entry resolves). No `mirror.git/worktrees/` directory exists, so no
   agent-writable file lives in the mirror. The "fallback" paragraph above is therefore the primary design, and
   `git worktree add/prune` is not used for workspaces (`repair` still runs `git worktree prune` to tidy a mirror of an older layout). Provisioning workspaces through a single method in `MirrorManager` also allows sparse or shared checkouts to replace full reference clones if measured triage worktree disk usage warrants it.
2. **`GitCommand.forFreshWorkspace(home, jobId)` is a narrow exception to rule 1 of §9.1.** The daemon runs one
   `git checkout --detach --force <sha>` inside the new workspace, and only at provisioning: after any leftover directory
   was deleted and the repository was created by the daemon itself, and before the container starts. No agent has had
   write access to it at that point.
3. **Upstream fetch is limited to `master`:** `+refs/heads/master:refs/remotes/upstream-jdk/master`, without tags.
   The thousands of `pr/*` branches of `openjdk/jdk` are never fetched.
4. **`checkCleanMerge` uses `git merge-tree --write-tree`**, not a scratch worktree. A conflict exits 1 with nothing on
   stderr (`--no-messages`); a bad object also exits 1 but with text on stderr, so exit 1 with non-blank stderr is an error.
5. **Origin refs.** Heads go to `refs/remotes/origin/*` (pruned). Tags are fetched to `refs/tags/*` without `+` and without
   prune. If origin moves a tag, `fetchOrigin` fails with `ProcessException` instead of overwriting a release tag.
6. **Intake refs are deleted with the job directory** (decided 2026-12-02). The code is
   `IntakeRepository.deleteMirrorRef(jobId)` (`git update-ref -d` under the mirror lock, idempotent), called by the
   supervisor's sweeps and requeue and by the disk guard (`MirrorManager` is unchanged). The recovery pass deletes orphan
   refs. Removing a ref frees no disk until the `git gc` of the disk guard (or of `jchaosctl gc`) runs.
7. **Intake checks** also reject symbolic links (mode `120000`), submodules (mode `160000`), any `.git` path component and
   any `.github` path component. `IntakeRepository` requires a full 40-hex commit id. The bundle limit is the constant 64 MiB.
8. **`DefaultProcessRunner`** ignores relative and empty `PATH` entries when it resolves an executable, and on a timeout it
   kills the parent first and then a descendant set listed beforehand.
