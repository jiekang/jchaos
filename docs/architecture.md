# jchaos: Autonomous JDK 11 Maintenance Architecture

> This document describes the **target** architecture only.

## 1. Executive Summary

`jchaos` is an **experiment and demonstration of autonomous, AI-driven maintenance** of an OpenJDK distribution
([section 1.1](#11-purpose-goals-and-non-goals)). It is a **long-running Quarkus-based daemon (`jchaosd`) on a Linux x64 machine** that orchestrates the maintenance of
an OpenJDK 11 distribution held on the **`master` branch** of the target repository, `github.com/jiekang/jchaos` by
default (configurable with `repo.slug`, [section 10.1](architecture/configuration-and-operations.md#101-jchaosproperties-defaults)). Backports are merged into
`master`, and releases are cut onto `release/*` branches where the release tags are created, so merging into `master` never
stops. The separate **`jchaos` branch** holds only the jchaos system itself
(docs, scripts, skills, and code, [section 2.1](#21-branch-model)). The daemon does not do the engineering work itself. It
decides *what* work exists, *when* it may run, and *where* it runs, and it spawns short-lived **rootless Podman containers**
that run the **IBM Bob CLI** with a task-specific skill to perform that work.

Three clocks drive the system:

| Clock | Cadence | Purpose |
|-------|---------|---------|
| Daily scan | once per day (default 02:00 UTC) | Ingest new commits from `openjdk/jdk`, have an agent triage every commit, and publish the list of backport candidates |
| Ledger watch | every 60 seconds | Detect changes in the ledger (SQLite plus GitHub Issues/PRs) and spawn author, review, or fix agents |
| Supervisor tick | every 5 seconds | Reap finished containers, enforce timeouts, start queued jobs within the concurrency cap |

In **production mode** the system is **fully autonomous**. No state or outcome waits for a human: accepted candidates are
queued for backporting automatically, every decision is made by an agent or by deterministic daemon code, and the
daemon ignores human labels and comments on candidates and PRs. The only human controls are operator kill switches
(`PAUSE` file, `jchaosctl pause`, `resume`, and `cancel`, and the `jchaos-paused` label). In **stage mode**
(`jchaos.mode=stage`) the daemon performs only the ingestion and triage half of the daily scan and publishes its
verdicts, so a human can read and judge the triage before any backport work starts. The human only reads what the
system wrote and does not interact with it: a correction is made by changing the triage skill and redeploying.
**Stage mode is the only place where human review takes part.** Nothing is authored, pushed, reviewed, merged, or
tagged until the operator promotes the daemon to production mode
([section 3.5](architecture/daemon-design.md#35-operating-modes)). The rest of this
document describes production mode unless it says otherwise. Every backport PR ends in one of two states, **merged** into
`master` by the system after its gates pass, or **closed** by the system with a recorded reason. The only source of
backports is the mainline repository `openjdk/jdk`. On each date of a configured **release schedule** (the third Tuesday
of the month, following the upstream OpenJDK critical patch update dates), the system cuts a release branch at the
`master` tip, verifies it, and tags the commit there if the verification succeeds, while backports continue to merge
into `master` ([section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging)). The build and test gate is
delegated to the repository's existing OpenJDK GitHub Actions workflows. When only tests fail on a PR the reviewer has approved, a **CI assessor agent** reviews the failed test results and judges whether they are related to the PR. If it is sufficiently sure they are not, and the daemon's own checks agree, the daemon records a waiver and may merge that head despite the failure ([section 8.3.1](architecture/pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)).

### 1.1 Purpose, goals, and non-goals

**Purpose.** `jchaos` demonstrates, end to end and on a real repository (by default `github.com/jiekang/jchaos`, configurable with `repo.slug`), that the routine
maintenance of an OpenJDK update release can be run by AI agents under a deterministic control plane: finding fixes in
`openjdk/jdk`, deciding which belong in JDK 11, adapting and building them, reviewing them, verifying them through CI,
merging them, and tagging releases on the monthly upstream release schedule. It is an experiment. It has **no external
consumers**, and its tags carry **no support or quality guarantees**.

**Goals.**

* Show the full pipeline working unattended in production mode: scan, triage, author, review, fix, gate, merge, release.
* **Every release tag is a JDK that compiles and runs.** The Merge Gate and the release use the same CI
  condition (no baseline tolerance), except that the gate may waive failed *tests* a CI assessor agent judges
  unrelated to the PR ([section 8.3.1](architecture/pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)). Builds are never waived, a release
  gets no waiver, and a tag is created only when the full CI run of the release branch and the
  `release.sh` build and version check all pass ([section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging)). A failed
  verification creates no tag, and a human repairs `master`, creates a new release branch, and has the daemon verify and tag it with
  `jchaosctl release-verify`.
* Keep the agents safe to run: agents have no GitHub access, and all side effects pass through deterministic,
  auditable daemon code.
* Survive crashes, reboots, and provider outages without duplicating or losing work ([section 3.4](architecture/daemon-design.md#34-crash-and-reboot-recovery)).
* Be inspectable: a reader can follow every decision through the GitHub ledger and the audit trail.

**Non-goals.**

* Producing binary builds or any deliverable other than release tags. A release is a tag on a `release/*` branch.
* Support guarantees, security advisories, or tags that downstream users can rely on.
* Human approval of work in production mode (stage mode is the only human review).
* Throughput beyond what demonstrates the pipeline. The merge train merges one PR at a time and each merge needs a full CI run.
* Backporting from, or reading anything of, `openjdk/jdk11u`. Commits come only from `openjdk/jdk`, and the system
  does not track the content of upstream JDK 11 update releases.
* Replacing the upstream OpenJDK update process or contributing back to it.

**Success criteria.** In stage mode, the daily scan runs, every commit since `scan.since` is triaged, and the candidate
issues and daily summary are published with no refused operation. In production mode, backport PRs are opened,
reviewed, gated by GitHub Actions, and squash-merged into `master` without human action, a release branch and tag are
created on each scheduled release date once the verification succeeds, and killing the daemon at any point and
restarting it resumes with no duplicate GitHub objects.

---

## 2. High-Level Architecture

```mermaid
flowchart TD
    subgraph Upstream
        JDKMain["openjdk/jdk"]
        JBS["JBS (bugs.openjdk.org)"]
    end

    subgraph Host["Linux x64 host (systemd service)"]
        subgraph Daemon["jchaosd (single Quarkus process)"]
            Sched["Daily Scheduler"]
            Watch["Ledger Watcher (60 s)"]
            Disp["Dispatcher"]
            Sup["Container Supervisor"]
            Gate["Merge Gate"]
            GH["GitHub Gateway (sole writer to GitHub)"]
        end
        DB[("SQLite state.db")]
        Mirror[("Bare mirror + worktrees")]
        Ccache[("ccache volume")]
        Podman["Podman (rootless)"]
    end

    subgraph Containers["Ephemeral agent containers (non-root)"]
        TriageC["triage agent"]
        AuthorC["author agent"]
        ReviewC["reviewer agent"]
        FixC["fixer agent"]
        CiC["CI assessor agent"]
    end

    GitHub[("GitHub: Issues = ledger, PRs, backport branches, master (merges), release branches (release tags)")]
    Actions["GitHub Actions: OpenJDK build + test workflows"]

    JDKMain --> Mirror
    TriageC -->|"agent reads JBS"| JBS
    Sched --> DB
    Watch <--> DB
    Watch <-->|"poll issues, PRs, reviews (ETag)"| GH
    GH <--> GitHub
    GitHub -->|"push triggers CI"| Actions
    Actions -->|"run and job results, failed-job logs (poll)"| GH
    Watch -->|"jobs, incl. ci-assess for failed tests on an approved PR (T15)"| Disp
    Disp --> Sup
    Sup --> Podman
    Podman --> Containers
    Mirror -->|"worktree bind mount"| Containers
    Ccache --> Containers
    Containers -->|"result.json + commits in worktree"| Sup
    Sup --> Gate
    Gate --> GH
    Gate -->|"merge state, CI waivers"| DB
```

Key property: **containers never write to GitHub, and the daemon never reads JBS.** Containers produce commits in their
worktree and a `result.json`, and fetch JBS data themselves when they need it.
The daemon validates the result, then pushes branches, opens PRs, posts reviews, and merges ([section 8](architecture/pull-request-lifecycle.md#8-pull-request-lifecycle)). Builds and
tests of PR heads are run by the repository's existing OpenJDK GitHub Actions workflows, not by the daemon host.

The daemon is **poll-based**. It exposes no network listener and receives no webhooks. Although it is a Quarkus
application, its HTTP server is disabled and Quarkus is used for dependency injection, scheduling, configuration,
JDK `HttpClient` for GitHub access, and lifecycle management ([section 3.1](architecture/daemon-design.md#31-process-model)).

### 2.1 Branch model

The repository has two long-lived branches with disjoint contents and different owners, plus daemon-created release
branches that hold the tagged commits.

| Branch | Contents | Written by |
|--------|----------|-----------|
| `master` | The JDK 11 source tree being maintained (the code, `.github/workflows`, and `.jcheck` of the distribution). It is already a JDK 11 tree, at version 11.0.34 dated 2027-01-19 in `make/autoconf/version-numbers` | By design only the daemon (branch protection should block direct pushes), by squash-merging `backport/*` and `release-prep/*` PRs through the GitHub API. Merging is never paused for a release. The one exception is a **human operator** repairing a `verification_failed` release ([section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging)), outside the daemon. |
| `release/<tag>-<short-sha>` | A pointer to the `master` commit (`base_sha`) selected for one release, for example `release/jdk-11.0.34-ga-1a2b3c4d5e6f`. The release is verified here and its release tag (for example `jdk-11.0.34-ga`) is created on this branch tip, on a date of the release schedule ([section 5.4.1](architecture/jobs-and-scheduling.md#541-release-schedule)). | The daemon creates it once at `base_sha`. After a `verification_failed` release, the **human operator** creates a replacement branch, outside the daemon, and names it to `jchaosctl release-verify`. A release branch is never updated, force-pushed, or deleted by the daemon. The operator may delete the branch of an abandoned release manually ([section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging)). |
| `jchaos` | Only the jchaos system: `jchaos/docs/` (these documents), `jchaos/skills/`, `jchaos/scripts/` (including the `release` script), `jchaos/docker/` (`Dockerfile.agent`), and `jchaos/daemon/` (the Maven module that builds `jchaosd` and `jchaosctl`, [development guide](development.md)). It holds no JDK source and no `.github/workflows`. The untracked, gitignored directory `jchaos/bobshell/` (the operator's local Bob Shell install, copied into the agent image, [section 7.1](architecture/agent-containers.md#71-image)) sits beside them in a working copy but is never committed. | Humans (development of the jchaos system). The daemon never writes to it. |

Other branches created by the daemon: `backport/JDK-<id>-<slug>` (short-lived, one per candidate, based on the `master` tip) and
`release-prep/<version>` (short-lived, one deterministic version-bump commit on the `master` tip, [section 5.4.2](architecture/jobs-and-scheduling.md#542-version-bump)).

Consequences:

* Every backport PR targets `master`, and every worktree for an `author`, `fix`, or `review` job is based on `master`
  or on a `backport/*` branch. A `release` job's worktree is based on its `release/*` branch.
* Because a release is pinned to its own branch, `master` is never frozen. Backports keep merging while the release is
  built, verified, and tagged, and anything merged after the release branch was cut belongs to the next release.
* The daemon, the agent image, the skills, and the release script are built and deployed from the `jchaos` branch. Agents
  read skills from the image (`/workspace/skills`), never from the JDK tree in `/workspace/jdk`, so a change on `master` cannot alter
  agent instructions.
* Because the `jchaos` branch has no `.github/workflows`, pushes to it start no CI. Only `backport/*`, `release-prep/*`,
  and `release/*` branches (which inherit the workflows from `master`) run the build and test gate.
* The GitHub Gateway pushes only to an allowlist of refs: `refs/heads/backport/*`, `refs/heads/release-prep/*`, new
  `refs/heads/release/*` branches, and new `refs/tags/*` release tags. It never pushes to `master` or `jchaos` directly,
  never force-pushes, never updates or deletes an existing release branch, and never moves or deletes an
  existing tag ([section 11](architecture/security-model.md#11-security-model)).

---

## Detailed Design Documents

| # | Document | Contents |
|---|----------|----------|
| 3 | [Daemon Design](architecture/daemon-design.md) | Quarkus process model and building blocks, components, lifecycle, crash and reboot recovery, and operating modes (stage and production) |
| 4 | [State Model: Hybrid Ledger](architecture/state-model.md) | SQLite vs GitHub responsibilities, labels, watch cycle, schema |
| 5 | [Jobs, Triggers, and Scheduling](architecture/jobs-and-scheduling.md) | Job kinds, trigger table, dispatch rules |
| 6 | [Daily Scan](architecture/daily-scan.md) | Upstream ingestion from `openjdk/jdk`, triage job creation, security classification, candidate publication |
| 7 | [Agent Containers](architecture/agent-containers.md) | Image, container contract, `result.json`, crash recovery policies, rationale |
| 8 | [Pull Request Lifecycle](architecture/pull-request-lifecycle.md) | State machine, opening PRs, review, Merge Gate, terminal outcomes |
| 9 | [Workspaces and Git Handling](architecture/workspaces-and-git.md) | Bare mirror, worktrees, ccache, disk guard |
| 10 | [Configuration and Operations](architecture/configuration-and-operations.md) | `jchaos.properties`, deployment, `jchaosctl` |
| 11 | [Security Model](architecture/security-model.md) | Credential separation, isolation, CI trust boundary |
| 12 | [Observability](architecture/observability.md) | Logs, audit trail, reports, alerting |
| 14 | [Data Formats](architecture/data-formats.md) | SQLite V1 DDL, `job.json` and `result.json` schemas, command-file format, `events.type` catalogue |

The [development guide](development.md) is not part of the numbered architecture: it covers the repository layout, the Java packages, the build, the tests, and the rules for changing the code.
