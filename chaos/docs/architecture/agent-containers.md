[← Architecture overview](../architecture.md)

# 7. Agent Containers

## 7.1 Image

* One image, `jchaos-agent:<version>`, built with `podman build` from `chaos/docker/Dockerfile.agent` on the **`jchaos` branch**: toolchain, Boot JDK 11, `jtreg`,
  `ccache`, Python, Git, and the IBM Bob CLI (version pinned), with `chaos/skills/`, `chaos/scripts/`, and the prompt
  templates `chaos/docker/prompts/<kind>.md` baked in at known paths (`/opt/chaos/skills`, `/opt/chaos/scripts`,
  `/opt/chaos/prompts`). The JDK source is never in the image. It arrives only as the `master`-based worktree.
* Base image is a minimal Red Hat UBI image from `registry.redhat.io`. The image runs as non-root UID 1001, is rebuilt
  on a schedule for security patches, and is scanned before use.
* The version is pinned by tag in `chaos.properties`. The daemon never pulls `latest` implicitly.
* Bob Shell loads skills from `~/.bob/skills/`. Because the root filesystem is read-only, the container's `HOME` is a
  `tmpfs` (`/home/agent`), and the entrypoint creates `~/.bob/skills` as a symlink to `/opt/chaos/skills`, so the
  worktree stays clean of agent files.
* Skills in `chaos/skills/`: `chaos-job-contract` (container layout, `job.json`, `result.json` schema, safety rules,
  read first by every job), `triage-patch`, `backport-author` (with `fix-mode.md` for `fix` jobs), and
  `backport-reviewer` (with `jdk11-compat.md`). The `release` job uses no skill and runs `chaos/scripts/release.sh` against a detached worktree at the head of its `release/*` branch. The `result.json` JSON schema the
  daemon validates against is `chaos/skills/chaos-job-contract/result.schema.json`.

## 7.2 Container contract

| Aspect | Specification |
|--------|---------------|
| Command | The entrypoint (`/opt/chaos/scripts/agent-entrypoint.sh`) runs, in `/workspace`: `bob run --mode agent --trust --accept-license --format stream-json --max-turns <n> --max-cost <c>`, with the prompt on stdin taken from `/opt/chaos/prompts/<kind>.md` (a fixed template that names the skill to follow, `/job/job.json`, and the job kind, with no candidate text in it). The stream goes to `/job/bob.jsonl`. `bob run` pre-approves every tool, so the container is the only sandbox. The `release` kind runs `/opt/chaos/scripts/release.sh` instead and does not call Bob |
| Mounts | Worktree at `/workspace` (read-write); ccache volume at `/ccache` (read-write); skills at `/opt/chaos/skills` (read-only, linked into `~/.bob/skills`); job directory `/job` (read-write, holds `job.json` in and `result.json`, `agent.log`, `bob.jsonl` out); `tmpfs` for `/tmp` and `/home/agent` |
| Environment | `BOB_API_KEY` only (an Inference-scope key, so `--team-id` is not needed). **No `GITHUB_API_KEY`** and no git credentials. The `release` container receives no secret at all. |
| Network | Outbound HTTPS to the Bob endpoint and to `bugs.openjdk.org` (JBS, fetched by the agent). The worktree is already populated, so the container needs no GitHub access. |
| Limits | `--cpus` (= `limits.build-jobs`), `--memory` (default 9 GB), `--pids-limit`, a per-kind wall-clock timeout (`author` 90 min, `fix` 60 min, `review` 60 min, `triage` 15 min, `release` 120 min), and per-kind Bob caps `bob.max-turns.<kind>` and `bob.max-cost.<kind>` ([section 10.1](configuration-and-operations.md#101-chaosproperties-defaults)) |
| Hardening | Rootless Podman, non-root user, `--userns=keep-id` so bind-mounted worktrees stay writable by the service user, read-only root filesystem with `tmpfs` for `/tmp`, `--cap-drop=ALL`, `--security-opt=no-new-privileges` |
| Build parallelism | `make JOBS=<cpus per container>`, set from `limits.build-jobs` (default: host cores divided by `limits.max-containers`) |
| Labels | `jchaos.job_id`, `jchaos.bug_id`, `jchaos.kind` (used by the recovery pass) |
| Exit | 0 with a valid `result.json` means the agent finished. Anything else is a failed attempt, except the infrastructure faults of [section 7.5](#75-container-failure-modes-and-crash-recovery-policies). The `release` kind is judged by its exit code alone (0 pass, non-zero fail), with its output in `/job/release.log`. |

## 7.3 `result.json` contract

Written by the agent into `/job/result.json` and **validated by the daemon against a JSON schema** before use. Any
free-text field is treated as untrusted data.

```json
{
  "schema": "jchaos.result.v1",
  "kind": "author",
  "bug_id": "JDK-8212345",
  "outcome": "ACCEPT | EXCLUDE | READY | CANNOT_BACKPORT | CI_UNRELATED | APPROVE | REQUEST_CHANGES | REJECT",
  "security": true,
  "prerequisites": [{"bug_id": "JDK-8200001", "commit": "<full sha of the openjdk/jdk commit>"}],
  "head_sha": "<git sha of the final commit, author and fix only>",
  "summary": "short text",
  "adaptations": ["..."],
  "build": {"status": "pass|fail", "log": "build.log"},
  "tests": {"status": "pass|fail|skipped", "targets": ["..."], "log": "jtreg.log"},
  "findings": [{"severity": "blocker|major|minor", "file": "...", "note": "..."}]
}
```

`security` is required for `triage` and omitted for the other kinds. Allowed outcomes per kind are `ACCEPT` or
`EXCLUDE` for `triage`, `READY` or `CANNOT_BACKPORT` for `author`, `READY`, `CANNOT_BACKPORT`, or `CI_UNRELATED` for `fix`, and `APPROVE`, `REQUEST_CHANGES`, or
`REJECT` for `review`. There is no outcome that asks a human for help, and no `UNSURE`. The `release` kind produces no
`result.json`. The authoritative definitions are `chaos/skills/chaos-job-contract/result.schema.json` (output) and
`chaos/skills/chaos-job-contract/job.schema.json` (the `job.json` input), both described in [section 14](data-formats.md).

* `prerequisites` is allowed only with `ACCEPT` (triage) or `CANNOT_BACKPORT` (author, fix), and the daemon verifies and
  sequences them ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)).
* `CI_UNRELATED` (fix only, for CI feedback) makes no commit, and the daemon retriggers CI with an empty commit, at
  most twice per PR ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)).
* A `review` `APPROVE` must include `tests` with `status` `pass` (or an explained `skipped`): the reviewer re-runs the
  author's `tests.targets`, which the daemon passes in `job.json` as `test_targets`.

The daemon never believes the agent's `build` or `tests` claims for merging. It uses them as hints and
re-checks with the gate ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). The one test
evidence the gate does rely on beyond CI is the reviewer's re-run of the backport's own test targets (G1), because those
tests may not be part of the workflow's tier1 groups.

## 7.4 Why a container per job

A fresh container per job gives a clean build environment, bounded resources, easy cancellation (`podman kill`),
no cross-job contamination, and an isolation boundary around code that is being driven by a language model.

## 7.5 Container Failure Modes and Crash Recovery Policies

When a container terminates unexpectedly or fails to produce a valid `result.json`, the daemon applies deterministic
classification and recovery policies based on the root cause.

### 7.5.1 Crash and Failure Classification

Container failures are strictly partitioned into two categories:

| Failure Category | Examples & Detection | State Recorded | Attempt Accounting | Retry Policy |
|------------------|----------------------|----------------|--------------------|--------------|
| **Infrastructure / Host Fault** | • Host reboot / power loss (detected via `boot_id` mismatch in recovery pass)<br>• Podman runtime launch/socket failure<br>• Local disk full / filesystem error<br>• Daemon graceful shutdown (`SIGTERM` within grace period)<br>• **Bob authentication error** (bad or expired `BOB_API_KEY`) or **Bob API / network outage** (found in the final `result` or `error` event of `/job/bob.jsonl`, or in the container stderr) | `LOST` or `INTERRUPTED`, or `FAILED` with `failure_reason: BOB_UNAVAILABLE` (not counted) | **Does NOT consume attempt** (`attempt` counter preserved) | Requeued when the system / daemon is healthy. A Bob auth or outage error also pauses the dispatcher for 15 minutes, and the third consecutive occurrence raises an alert ([section 12](observability.md#12-observability)). Fresh worktree allocated. |
| **Workload / Agent Crash** | • OOM Kill (`ExitCode=137` or `OOMKilled=true` in `podman inspect`) during build or test execution<br>• Process crash / SEGV (`ExitCode=139` or non-zero exit of `bob` or toolchain)<br>• Wall-clock timeout exceeded (`podman kill` by supervisor)<br>• **`--max-turns` or `--max-cost` reached** before a valid `result.json` (`failure_reason: LIMIT_REACHED`)<br>• Early exit (0 or non-zero) with missing or schema-invalid `result.json` | `FAILED` | **Consumes attempt** (`attempt` counter incremented) | Requeued with exponential backoff (5 min, 30 min, 3 h) up to `limits.max-attempts` (default 3). Candidate marked `failed` if attempts exhausted. |

### 7.5.2 Supervisor Reaping Protocol

During each 5-second tick, the Container Supervisor checks all active containers:

1. **State inspection**: For each container, the supervisor inspects `State.Running`, `State.ExitCode`, and `State.OOMKilled`.
2. **Timeout enforcement**: If `now - started_at > wall_clock_timeout`, the supervisor sends `podman kill -s SIGKILL <container_id>`, marks the job `FAILED` with `failure_reason: "TIMEOUT"`, and increments `attempt`.
3. **Log and metadata capture**:
   - Captures `podman logs` to `jobs/<job_id>/container-stderr.log`.
   - Dumps `podman inspect` output to `jobs/<job_id>/inspect.json` (retaining exit codes and resource usage stats).
   - Any live-streamed files in the bind mount (`agent.log`, `build.log`, `jtreg.log`) remain intact in `jobs/<job_id>/`.
4. **Validation and result harvesting**:
   - If `ExitCode == 0` and `jobs/<job_id>/result.json` exists and conforms to the `jchaos.result.v1` schema, the job transition to `SUCCEEDED` is recorded.
   - If `State.OOMKilled == true` or `ExitCode == 137`, the job is marked `FAILED` with `failure_reason: "OOM_KILLED"`.
   - If `ExitCode != 0` or `result.json` is missing/corrupted, the supervisor inspects the last events of `/job/bob.jsonl`. A Bob authentication or API/network error marks the job as an infrastructure fault (`BOB_UNAVAILABLE`, no attempt consumed). A cost or turn limit `error` event marks it `FAILED` with `failure_reason: "LIMIT_REACHED"`. Otherwise the job is marked `FAILED` with `failure_reason: "NON_ZERO_EXIT_<code\>"` or `failure_reason: "INVALID_RESULT"`.
   - For the `release` kind, `ExitCode == 0` means pass and anything else means fail, and no `result.json` is read.
5. **Container teardown**: The container is removed with `podman rm -f <container_id>`.

### 7.5.3 Workspace Reset and Poison State Prevention

A crashed or killed container may leave a worktree in an inconsistent state (e.g., git index lock files, partial patches, untracked intermediate build artifacts).

* **Deterministic reset**: A retried job never reuses a crashed worktree. The supervisor deletes `worktrees/<job_id>/` and provisions a clean worktree from the base ref (`master` tip for `author`, PR branch tip for `fix`, the recorded release branch at `base_sha` for `release`).
* **Diagnostic retention**: For `FAILED` jobs, the worktree and job directory `jobs/<job_id>/` are retained on the host for **3 days** for offline inspection, unless the disk guard ([section 9](../architecture/workspaces-and-git.md)) triggers earlier pruning.
