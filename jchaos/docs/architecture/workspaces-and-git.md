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
├── worktrees/<job_id>/      # per-job git worktree, bind-mounted into the container
├── jobs/<job_id>/           # job.json, result.json, agent.log, bob.jsonl, build.log, jtreg.log, release.log
├── ccache/                  # shared compiler cache volume
├── backups/                 # daily state.db copies (7 kept)
└── logs/                    # daemon JSON logs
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
  `git worktree add`, `git worktree remove`, `git worktree prune`, and `git fsck`. Read-only commands (`git log`,
  `git show`, `git rev-list`) run without it.
* **Release branches and tags.** The daemon creates `release/<tag>-<short-sha>` at `base_sha` and pushes it as a new ref.
  After a `verification_failed`, the operator creates a replacement `release/<tag>-*` branch themselves and registers it
  with `jchaosctl release-verify` ([section 5.4.1](jobs-and-scheduling.md#541-release-schedule)). The daemon fetches and
  uses it like any daemon-created release branch but never creates, moves, or deletes it.
  Once the release job and CI run are terminal and both succeeded, it creates an annotated tag in the mirror (the scheduled release tag, for example
  `jdk-11.0.34-ga`, [section 5.4.1](jobs-and-scheduling.md#541-release-schedule)) pointing at the release branch tip, and pushes it as a new ref ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). Neither the
  branch nor the tag is ever updated, moved, re-created, or deleted by the daemon. If the tag name already exists on
  `origin` pointing at a different commit, the daemon raises an alert and does nothing.
* Worktrees are deleted after a job reaches a terminal state, except failed jobs which keep their worktree and logs for `retention.failed-worktree` (default 3 days) for diagnosis.
* **Git identity.** Every commit made by an agent or by the daemon uses `jchaos <jchaos@users.noreply.github.com>`.
  The agent gets it through `git -c user.name=... -c user.email=...` on its commands when git has no identity, and the
  daemon sets it through `GIT_AUTHOR_*` and `GIT_COMMITTER_*` environment variables for its own commits and tags.
* Only the daemon pushes to GitHub. Because git worktrees share one object store, a container's `.git` file points into
  `mirror.git`. The mirror is mounted read-only apart from the worktree's own admin directory. Reference clones are
  the fallback if this mount layout does not work.
* The `jchaos` branch is fetched into the mirror like any other `origin` head, but no worktree is created from it. The
  daemon, image, skills, and release script are built and deployed from it by a human operator ([section 10.2](configuration-and-operations.md#102-deployment)).
* After a crash or reboot the recovery pass repairs the mirror (stale locks, `git worktree prune`, `git fsck`, re-clone if corrupt)
  and recreates the worktrees of requeued jobs from scratch ([section 3.4.3](daemon-design.md#343-recovery-pass)).
* Disk guard: if free space falls below `limits.min-free-gb` (default 40) the Dispatcher stops starting jobs and the daemon
  garbage-collects the oldest finished worktrees and prunes ccache to its size cap.
