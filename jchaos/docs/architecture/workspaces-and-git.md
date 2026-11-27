[← Architecture overview](../architecture.md)

# 9. Workspaces and Git Handling

One persistent **bare mirror** on the host holds the `origin` (`jiekang/jchaos`) and upstream remotes. Each task gets a **`git worktree`**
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
├── worktrees/<job_id>/      # per-job git worktree, bind-mounted into the container (UNTRUSTED, see the trust boundary below)
├── intake/<job_id>.git/     # daemon-owned bare repository that receives the agent's commits (author and fix jobs)
├── jobs/<job_id>/           # job.json, result.json, result.bundle, agent.log, bob.jsonl, build.log, jtreg.log, release.log (UNTRUSTED output)
├── ccache/                  # shared compiler cache volume
├── backups/                 # daily state.db copies (7 kept)
└── logs/                    # daemon JSON logs, daily files; files older than 90 days are removed (observability.md)
```

* The daemon refreshes `mirror.git` before creating each worktree (`git worktree add` from the up-to-date
  `origin/master` ref), so the author always starts from the current `master` tip.
* Worktrees for `fix` and `review` jobs are created from the PR branch tip. A `release` job's worktree is created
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
* **Git identity.** Every commit made by an agent or by the daemon uses `jchaos <jchaos@users.noreply.github.com>`.
  The agent gets it through `git -c user.name=... -c user.email=...` on its commands when git has no identity, and the
  daemon sets it through `GIT_AUTHOR_*` and `GIT_COMMITTER_*` environment variables for its own commits and tags.
* Only the daemon pushes to GitHub. Because git worktrees share one object store, a container's `.git` file points into
  `mirror.git`. The mirror is mounted read-only apart from the worktree's own admin directory, which therefore belongs
  to the agent (see below). Reference clones, whose `.git` directory lies entirely inside the job's own directory and
  whose objects come from the read-only mirror through alternates, are the fallback if this mount layout does not work.
  A reference clone needs a mirror that never prunes objects (the daemon runs no `git gc --prune`).
* The `jchaos` branch is fetched into the mirror like any other `origin` head, but no worktree is created from it. The
  daemon, image, skills, and release script are built and deployed from it by a human operator ([section 10.2](configuration-and-operations.md#102-deployment)).
* After a crash or reboot the recovery pass repairs the mirror (stale locks, `git worktree prune`, `git fsck`, re-clone if corrupt)
  and recreates the worktrees of requeued jobs from scratch ([section 3.4.3](daemon-design.md#343-recovery-pass)).
* Disk guard: if free space falls below `limits.min-free-gb` (default 40) the Dispatcher stops starting jobs and the daemon
  garbage-collects the oldest finished worktrees and prunes ccache to its size cap.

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
   exits, runs `git bundle create /job/result.bundle <base_sha>..HEAD` inside the container ([section 7.2](agent-containers.md#72-container-contract)).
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

   The intake repository is deleted with the job, and kept with a failed job for `retention.failed-worktree`.
   `triage`, `review`, and `release` jobs have no git harvest: the daemon reads only `result.json` (or `release.log`)
   and the exit code. The `release` container has no network and no secret, so there is nothing to harvest from it.
3. **Hardened git for every daemon-side call.** All `git` processes of the daemon are built by one factory in the
   `jchaos.git` package (`GitCommand`, work package 2.7). It sets `GIT_CONFIG_GLOBAL=/dev/null`, `GIT_CONFIG_NOSYSTEM=1`,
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
