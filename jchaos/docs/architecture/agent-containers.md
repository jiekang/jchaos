[← Architecture overview](../architecture.md)

# 7. Agent Containers

## 7.1 Image

* One image, `jchaos-agent:<version>`, built with `podman build` from `jchaos/docker/Dockerfile.agent` on the **`jchaos` branch**: toolchain, Boot JDK 11, `jtreg`,
  `ccache`, Python, Git, and the IBM Bob CLI (Bob Shell), with `jchaos/skills/`, `jchaos/scripts/`, and the prompt
  templates `jchaos/docker/prompts/<kind>.md` baked in at known paths (`/opt/jchaos/skills`, `/opt/jchaos/scripts`,
  `/opt/jchaos/prompts`). The JDK source is never in the image. It arrives only as the `master`-based worktree. The exact
  package list and toolchain versions are decided by the implementer in the Dockerfile (the open image
  questions are in [`plan.md`](../plan.md)). The Boot JDK 11 and `jtreg` are **not downloaded** during the build: the
  operator places them as local files in `jchaos/docker/`, and the Dockerfile `COPY`s them in after verifying their
  pinned checksums (the build fails on a mismatch or a missing file). Like `jchaos/bobshell/`, the files are listed in `.gitignore` and never committed.
* **Bob Shell comes from a local install**, not from a registry. The operator places the Bob Shell install in
  `jchaos/bobshell/` (untracked and listed in `.gitignore`, never committed) before building, and the Dockerfile `COPY`s it
  into the image and puts `bob` on the `PATH`. The build **fails with a clear message** if `jchaos/bobshell/` is missing or does
  not contain a runnable `bob`. The Bob Shell version (the **first line** of `bob --version`, for example `2.1.0`; the second line, `commit: <hash>`, is not part of it) is recorded as the image label `jchaos.bob-version` and in the image tag. The daemon only requires the label to be non-blank and parses nothing.
* Base image is a minimal Red Hat UBI image from `registry.redhat.io`. The image runs as non-root UID 1001, is rebuilt
  on a schedule for security patches, and is scanned before use.
* The image tag is pinned in `jchaos.properties` (`image.tag`). The daemon never pulls `latest` implicitly.
* Bob Shell loads skills from `~/.bob/skills/`. Because the root filesystem is read-only, the container's `HOME` is a
  `tmpfs` (`/home/agent`), and the entrypoint creates `~/.bob/skills` as a symlink to `/opt/jchaos/skills`, so the
  worktree stays clean of agent files.
* Skills in `jchaos/skills/`: `jchaos-job-contract` (container layout, `job.json`, `result.json` schema, safety rules,
  read first by every job), `triage-patch`, `backport-author` (with `fix-mode.md` for `fix` jobs), and
  `backport-reviewer` (with `jdk11-compat.md`). The `release` job uses no skill and runs `jchaos/scripts/release.sh` against a detached worktree at the head of its `release/*` branch. The `result.json` JSON schema the
  daemon validates against is `jchaos/skills/jchaos-job-contract/result.schema.json`.
* **Skills are part of the image, not a mount** (owner decision, 2026-12-02). They are versioned with the image tag, so a
  job is reproducible from its tag, and no host directory exists that could change the skills of a later job. A change
  to a skill, a prompt template, or a script needs a new image build and a new `image.tag`.

## 7.2 Container contract

| Aspect | Specification |
|--------|---------------|
| Command | The entrypoint (`/opt/jchaos/scripts/agent-entrypoint.sh`) runs, in `/workspace`: `bob run --mode agent --trust --accept-license --format stream-json --max-turns <n> --max-cost <c>`, with the prompt on stdin taken from `/opt/jchaos/prompts/<kind>.md` (a fixed template that names the skill to follow, `/job/job.json`, and the job kind, with no candidate text in it). The stream goes to `/job/bob.jsonl`. For `author` and `fix` jobs the entrypoint then runs `git bundle create /job/result.bundle <base_sha>..HEAD`, which is how the commits reach the daemon ([section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)). `bob run` pre-approves every tool, so the container is the only sandbox. The `release` kind runs `/opt/jchaos/scripts/release.sh` instead and does not call Bob |
| Mounts | Worktree at `/workspace` (read-write); ccache volume at `/ccache` (read-write); skills at `/opt/jchaos/skills` (baked into the image, not a mount, see [section 7.5.4](#754-implementation-notes-and-deviations-wp24-and-wp25-jchaossupervisor); linked into `~/.bob/skills`); job directory `/job` (read-write, holds `job.json` in and `result.json`, `result.bundle`, `agent.log`, `bob.jsonl` out); `tmpfs` for `/tmp` and `/home/agent`. Nothing else of the host is mounted. The worktree, its git metadata, and everything in `/job` are **untrusted output** ([section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)) |
| Environment | `BOB_API_KEY` as the only secret (an Inference-scope key, so `--team-id` is not needed), plus the non-secret `HTTPS_PROXY` / `https_proxy` pointing at the allowlist proxy ([Network](#network-egress)). **No `GITHUB_API_KEY`** and no git credentials. The `release` container receives no secret at all. |
| Network | `triage`, `author`, `review`, and `fix`: only the Podman network `network.name` (internal, no route out) and the allowlist HTTPS proxy, see [Network egress](#network-egress). `release`: `--network none`, no network at all. A release that needs the network is a bug in `release.sh` |
| Limits | `--cpus` (= `limits.build-jobs`), `--memory` (`limits.memory-gb`, default 9 GB), `--pids-limit` (`limits.pids`), a per-kind wall-clock timeout (`timeout.<kind>`: `author` 90 min, `fix` 60 min, `review` 60 min, `triage` 15 min, `release` 120 min), and per-kind Bob caps `bob.max-turns.<kind>` and `bob.max-cost.<kind>` ([section 10.1](configuration-and-operations.md#101-jchaosproperties-defaults)) |
| Hardening | Rootless Podman, non-root user, `--userns=keep-id` so bind-mounted worktrees stay writable by the service user, read-only root filesystem with `tmpfs` for `/tmp`, `--cap-drop=ALL`, `--security-opt=no-new-privileges` |
| Build parallelism | `make JOBS=<cpus per container>`, set from `limits.build-jobs` (default: host cores divided by `limits.max-containers`) |
| Labels | `jchaos.job_id`, `jchaos.bug_id`, `jchaos.kind` (used by the recovery pass) |
| Exit | 0 with a valid `result.json` means the agent finished. Anything else is a failed attempt, except the infrastructure faults of [section 7.5](#75-container-failure-modes-and-crash-recovery-policies). The `release` kind is judged by its exit code alone (0 pass, non-zero fail), with its output in `/job/release.log`. |

### 7.2.1 Implementation notes and deviations (WP2.2, `jchaos.podman.CliPodmanClient`)

Verified with rootless Podman 5.8.9, SELinux enforcing, host UID 1000, an image with `USER 1001`. Where this subsection and the table above differ, this subsection is current.

* **Workspace mounts (decision of the project owner).** The workspace is a reference clone, not a git worktree ([`workspaces-and-git.md` 9.2](workspaces-and-git.md#92-implementation-decisions-and-deviations-wp21)). `worktrees/<job_id>` is mounted read-write at `/workspace`, and `mirror.git/objects` read-only at the **same absolute path** as on the host, so `objects/info/alternates` resolves.
* **`:z` on every bind mount.** Without a shared SELinux label every bind mount fails with "Permission denied". The client appends `z` to every `--volume` (`host:container:z`, or `host:container:ro,z` for a read-only mount).
* **`--userns=keep-id:uid=1001,gid=1001`**, not plain `--userns=keep-id`. Plain `keep-id` maps the host UID (1000 here) to the same UID inside, so an image with `USER 1001` cannot write the mounts. With `uid=1001,gid=1001` the container's 1001 is the host service user, and files the agent writes are owned by that user on the host.
* **tmpfs.** `--tmpfs` accepts no `uid=` or `gid=`. A tmpfs with `mode=0700` or `0755` is owned by root and unusable by UID 1001. The client uses `--tmpfs /tmp:rw,nosuid,mode=1777` and `--tmpfs /home/agent:rw,nosuid,mode=1777` (world-writable with the sticky bit). The mounts are not `noexec`, so `configure` and `make` can run scripts from `/tmp`. They have no size limit of their own; what they hold counts against `--memory`.
* **The secret is visible in `podman inspect`.** `podman inspect` prints the value of `--env BOB_API_KEY` in `Config.Env`. `--env BOB_API_KEY` keeps the value off the command line, not out of `inspect`. `CliPodmanClient.inspectJson` therefore edits the parsed JSON before it is saved as `inspect.json`: `BOB_API_KEY=` and `GITHUB_API_KEY=` entries of every `Env` array are blanked, and the configured secret values are masked in every string. Container logs are masked the same way (`container-stderr.log`, mode 0600, written through a temporary file and a rename so that a symbolic link planted in the job directory is not followed).
* **Argument list** (golden-tested for every kind): `run --detach --pull=never --name`, the three labels, `--userns`, `--read-only`, the two `--tmpfs`, `--cap-drop=ALL`, `--security-opt=no-new-privileges`, `--cpus`, `--memory <n>g`, `--pids-limit`, `--network <name>` (`none` for `release`), `--workdir /workspace`, `--env HOME=/home/agent`, the `--env K=V` entries sorted by name, `--env BOB_API_KEY` (name only, agent kinds), the `--volume` entries, and the image last with no command: the image `ENTRYPOINT` (`agent-entrypoint.sh`) runs, and the kind is in the `JOB_KIND` variable.
* **Egress check.** `podman network inspect` must report `internal: true` (no container is started on any other network). Two short-lived containers of the agent image then run `curl --silent --show-error --head --max-time 15 --output /dev/null https://<host>/` with `HTTPS_PROXY` and `https_proxy` set. The allowed host must exit 0, the denied host must exit non-zero. Exit 125 to 127 (Podman or the image failed to start `curl`) counts as neither reachable nor refused. **The agent image must contain `curl`** (WP2.3 and WP7.1). The proxy host must be a plain DNS name (letters, digits, `.` and `-`). `EgressProxyCheck` (`jchaos.ops`) calls the client once per **exact** host of `proxy.allowed-hosts`, always with the denied host `example.org`, and passes only if the network is internal, every exact allowed host is reachable and `example.org` is refused. **Wildcard entries (`*.example.com`) are for the proxy only and are not probed**: a wildcard is not a name `curl` can resolve. The check reports how many it skipped, and it fails if the list has no exact host at all (nothing would be proven). It is a `DoctorCheck`, so `jchaosctl doctor` lists it and the daemon runs it at startup, where a failure refuses the start ([section 10.2](configuration-and-operations.md#102-deployment)). It has only fake-executable tests until WP7.2 verifies it against a real proxy.
* **Idempotence.** `podman inspect`, `kill` and `logs` of a missing container exit 125 with "no such container"; `rm --force --ignore` exits 0. `kill` therefore inspects after a failure and treats a missing or not-running container as success.


### 7.2.2 Implementation notes and deviations (WP2.3, stub image, entrypoint, prompts)

* **Files.** `jchaos/scripts/agent-entrypoint.sh` (the real entrypoint, shared by the stub and the real image), `jchaos/docker/prompts/{triage,author,fix,review}.md` (fixed text, no candidate-derived text), `jchaos/docker/Dockerfile.stub` and `jchaos/docker/stub/bob` (test only). Build from `jchaos/`: `podman build -f docker/Dockerfile.stub -t jchaos-agent:stub .`.
* **Stub base image (decision of the implementer, to review).** `registry.access.redhat.com/ubi10/ubi-minimal:latest` plus `git-core`, `python3` and `curl-minimal` from `microdnf`. It is the public UBI minimal image of Red Hat's registry (the same images as `registry.redhat.io`, which needs a login). The `latest` tag is acceptable for a test-only image. The real `Dockerfile.agent` (phase 7) should pin a digest and use `registry.redhat.io`.
* **Entrypoint behaviour beyond 13.3.1.**
  * `release` runs `exec /opt/jchaos/scripts/release.sh` first, before any agent check: it needs no key, no turns and no cost.
  * `JOB_KIND` is checked against the five kinds, `BOB_MAX_TURNS` against `^[0-9]+$`, `BOB_MAX_COST` against `^[0-9]+(\.[0-9]+)?$`, and the key against empty. A refusal exits 64 with a message that never contains the key. It exits before `bob` starts.
  * Bob's stderr is **appended** to `/job/agent.log` (the skills also append to it) **and copied to the container's own stderr**, which the supervisor saves as `container-stderr.log` and classifies. Bob prints authentication and outage failures only on stderr (see the shapes below), so without the copy they would look like an ordinary non-zero exit.
  * **Bundle.** For `author` and `fix`, if Bob exited 0 **and** `<base_sha>..HEAD` has commits, `git bundle create /job/result.bundle <base_sha>..HEAD` runs. With no commits (`CANNOT_BACKPORT`, `CI_UNRELATED`) no bundle is made, because git refuses an empty bundle; the daemon must accept a missing bundle for outcomes that make no commit, and treat a missing bundle with `READY` as `INVALID_RESULT`. `base_sha` is read from `/job/job.json` (the agent can overwrite that file) and must be 40 hex digits, else the entrypoint exits 64. git runs there with `core.hooksPath=/dev/null` and `core.fsmonitor=false`, because the agent owns `.git`. The bundle step is not a trust boundary: the daemon re-verifies the bundle ([section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)).
  * Test hooks: `JCHAOS_ROOT`, `WORKSPACE_DIR` and `JOB_DIR` override `/opt/jchaos`, `/workspace` and `/job` (as `release.sh` does).
* **Stub `bob` scenarios.** The stub accepts exactly the command line of 13.3.1 and a prompt that names `jchaos-job-contract` and `/job/job.json`, else exits 2, so an entrypoint or prompt regression is caught. The scenario is chosen by, in order: `/job/stub-scenario`, `STUB_SCENARIO`, the bug id of `job.json`, else `success`. Bug ids for the end-to-end harness: `JDK-9000001` success, `9000002` `limit_turns`, `9000003` `outage`, `9000004` `oom` (needs a container memory limit, else exit 99), `9000005` `timeout` (sleeps), `9000006` `invalid_result`, `9000007` `hostile` (plants fsmonitor, hooks, `diff.external`, textconv, `core.sshCommand`, credential helper, aliases and `.gitattributes` after a normal commit), `9000008` `missing_result`, `9000009` `nonzero_exit` (3), `9000010` `auth_error`, `9000011` `limit_cost`, `9000012` `hostile_commondir` (also plants a `commondir` redirection, so it makes no commit, and the result is `CANNOT_BACKPORT`). Every planted helper records a run by creating a file in `/tmp/jchaos-e2e-hostile` (`STUB_MARKER_DIR`) on the machine that runs it: after a hostile job the test asserts that directory is empty.
* **`bob.jsonl` event shapes (WP2.4), read from the Bob Shell 2.1.0 source, not yet run.** The install in `bob-2.1.0/` (`bob --version` prints `2.1.0` and then `commit: 8afc0007b`; the IBM documentation agrees with the shapes below, except that it also lists `last_message` on `result`, which the 2.1.0 `stream-json` renderer does not write) emits one JSON object per line, each with an ISO `timestamp`: `{"type":"message","role":"user"|"assistant","content":...,"isReasoning":...}`, `{"type":"tool_use","tool_name":...,"tool_id":...,"parameters":...}`, `{"type":"tool_result","tool_id":...,"status":"success"|"error",...}`, `{"type":"error","severity":"error","message":...}` and a final `{"type":"result","status":"success","stats":{"task_id","duration_ms","session_costs","max_cost","tool_calls",...}}`. There is **no `init` event and no error `code`**. What the source says about failures:
  * **A limit** is an `error` event (`The task reached the maximum of <n> turns.` or `The task reached the cost limit of <x> (spent: <y>).`) followed by the normal `result` event; the process then most likely exits 0, so the missing `result.json` and the last `error` event decide the classification.
  * **Authentication and outage failures are not events.** They are printed on stderr as `Error: <title>. <description>` (`Request Failed. Invalid or expired API key.`, `Connection Failed. Unable to connect to Bob's backend service…`, `Server Error. Bob's backend service is experiencing issues…`, `Rate Limit Exceeded…`) and the process exits 1 with no `result` event. That is why the entrypoint copies Bob's stderr to the container's stderr (above).
  * **Still unverified until a real run (phase 8, WP7.3):** the exact output and the exit codes of each case. The fixtures in `src/test/resources/bob-fixtures` and the stub follow these shapes and are replaced by real captures. An unknown final event stays a workload failure ([`implementation.md`](../implementation.md#139-risks-and-pre-decided-fallbacks)).


### Network egress

`triage`, `author`, `review`, and `fix` containers must reach only the Bob endpoint and `bugs.openjdk.org` (JBS, fetched by
the agent). Rootless Podman cannot filter by hostname, so the restriction is enforced by an **allowlist HTTPS proxy
container** that the operator runs next to the daemon. The proxy container is attached to **two** Podman networks: the
internal network `network.name` (which agent containers also join) and a second, non-internal network that gives it a
route out. The `release` container uses no network ([section 7.2](#72-container-contract)).

* The proxy accepts only `CONNECT` to hosts matching `proxy.allowed-hosts` (the Bob hosts that IBM lists for its firewall rules, and `bugs.openjdk.org`, port 443; the default list is in [section 10.1](configuration-and-operations.md#101-jchaosproperties-defaults))
  and refuses everything else. It terminates no TLS, so certificate verification stays end to end. It listens only on its
  interface of the internal network, publishes no host port (so nothing is bound to `0.0.0.0` or to the host), and is addressed by
  `proxy.url` through its container name on `network.name` (for example `http://jchaos-proxy:3128`).
* Agent containers join the Podman network `network.name`, created with `--internal` (no route to the outside), so the proxy is
  their only way out. The daemon passes `HTTPS_PROXY` (= `proxy.url`) to the container. The worktree is already populated, so
  no GitHub access is needed.
* The proxy implementation (for example Squid or tinyproxy, from `registry.redhat.io` or another trusted vendor) and its exact configuration are the operator's choice, and
  its host list is `proxy.allowed-hosts`. `jchaosctl doctor` and the daemon's startup check verify that the network exists and
  that a request through the proxy to every exact allowed host succeeds and to the denied host `example.org` fails (the check runs from short-lived containers of the agent image on `network.name`, because the proxy name resolves only there). The daemon refuses to start if
  this check fails. The source of Bob Shell 2.1.0 reads `HTTPS_PROXY` (and `https_proxy`, `HTTP_PROXY`, `ALL_PROXY`) at startup and routes its `fetch` traffic through it. That it sends nothing around the proxy (telemetry, MCP) and which hosts `bob run` needs with an API key are still to be verified in a real run ([`plan.md`](../plan.md)).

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
`result.json`. The authoritative definitions are `jchaos/skills/jchaos-job-contract/result.schema.json` (output) and
`jchaos/skills/jchaos-job-contract/job.schema.json` (the `job.json` input), both described in [section 14](data-formats.md).

* `prerequisites` is allowed only with `ACCEPT` (triage) or `CANNOT_BACKPORT` (author, fix), and the daemon verifies and
  sequences them ([section 5.3.1](jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)).
* `CI_UNRELATED` (fix only, for CI feedback) makes no commit, and the daemon retriggers CI with an empty commit, at
  most `limits.max-ci-retriggers` (default 2) times per PR ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)).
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
| **Infrastructure / Host Fault** | • Host reboot / power loss (detected via `boot_id` mismatch in recovery pass)<br>• Podman runtime launch/socket failure<br>• Local disk full / filesystem error<br>• Daemon graceful shutdown (`SIGTERM` within grace period)<br>• **Bob authentication error** (bad or expired `BOB_API_KEY`) or **Bob API / network outage** (found in the final `result` or `error` event of `/job/bob.jsonl`, or in the container stderr) | `LOST` or `INTERRUPTED`, or `FAILED` with `failure_reason: BOB_UNAVAILABLE` (not counted) | **Does NOT consume attempt** (`attempt` counter preserved) | Requeued when the system / daemon is healthy. A Bob auth or outage error also pauses the dispatcher for `bob.outage-pause` (default 15 minutes), increments `bob_unavailable_streak` in `sync_state`, and the third consecutive global occurrence raises an alert (evaluated by the alerting subsystem in Phase 4, [section 12](observability.md#12-observability)). Fresh worktree allocated. |
| **Workload / Agent Crash** | • OOM Kill (`ExitCode=137` or `OOMKilled=true` in `podman inspect`) during build or test execution<br>• Process crash / SEGV (`ExitCode=139` or non-zero exit of `bob` or toolchain)<br>• Wall-clock timeout exceeded (`podman kill` by supervisor)<br>• **`--max-turns` or `--max-cost` reached** before a valid `result.json` (`failure_reason: LIMIT_REACHED`)<br>• Early exit (0 or non-zero) with missing or schema-invalid `result.json` | `FAILED` | **Consumes attempt** (`attempt` counter incremented) | Requeued with the delays of `retry.backoff` (default 5 min, 30 min, 3 h) up to `limits.max-attempts` (default 3). Candidate marked `failed` if attempts exhausted. |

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
   - If `ExitCode != 0` or `result.json` is missing/corrupted, the supervisor inspects the last events of `/job/bob.jsonl` and the container stderr. A Bob authentication or API/network error marks the job as an infrastructure fault (`BOB_UNAVAILABLE`, no attempt consumed). A cost or turn limit `error` event marks it `FAILED` with `failure_reason: "LIMIT_REACHED"`. Otherwise the job is marked `FAILED` with `failure_reason: "NON_ZERO_EXIT_<code\>"` or `failure_reason: "INVALID_RESULT"`.
   - For the `release` kind, `ExitCode == 0` means pass and anything else means fail, and no `result.json` is read.
5. **Container teardown**: The container is removed with `podman rm -f <container_id>`.

### 7.5.3 Workspace Reset and Poison State Prevention

A crashed or killed container may leave a worktree in an inconsistent state (e.g., git index lock files, partial patches, untracked intermediate build artifacts).

* **Deterministic reset**: A retried job never reuses a crashed worktree. The supervisor deletes `worktrees/<job_id>/` and `intake/<job_id>.git/` (by recorded path, without following symlinks, [section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)) and provisions a clean worktree from the base ref (`master` tip for `author`, PR branch tip for `fix`, the recorded release branch at `base_sha` for `release`).
* **Diagnostic retention**: For `FAILED` jobs, the worktree and job directory `jobs/<job_id>/` are retained on the host for `retention.failed-worktree` (default **3 days**) for offline inspection, unless the disk guard ([section 9](../architecture/workspaces-and-git.md)) triggers earlier pruning. The job directory of a `SUCCEEDED` job is retained for `retention.job-logs` (default **14 days**), on the same terms. A retry starts with an empty job directory, so the logs of an earlier attempt are not kept (the events keep its reasons).

### 7.5.4 Implementation notes and deviations (WP2.4 and WP2.5, `jchaos.supervisor`)

Decisions of the implementer for the owner's review. Code: `ContainerSupervisor` (launch, tick, reap), `classify/BobOutcomeClassifier` (pure classification), `UntrustedFiles` (reads of agent-owned files), `LaunchRequest`, `LaunchResult`.

* **Order of the classification** (`BobOutcomeClassifier`): timeout, then the `release` rule (exit 0 passes, no `result.json`), then exit 0 with a valid result, then `OOM_KILLED` (`OOMKilled` or exit 137), then the tail of `bob.jsonl` and, for `BOB_UNAVAILABLE`, the tail of the container's stderr: `BOB_UNAVAILABLE`, `LIMIT_REACHED`, `NON_ZERO_EXIT_<code>`, `INVALID_RESULT`. Only the last event that is not a final `result` counts, and only when it is an `error`: an error Bob recovered from says nothing. A limit is recognised from the message of that event (`code`, absent in Bob 2.1.0, is read if present). Authentication and outage failures are recognised from the stderr lines `Error: Request Failed. Invalid or expired API key.`, `Error: Connection Failed…`, `Error: Server Error…`, `Error: Rate Limit Exceeded…` and the plain transport errors (`ECONNREFUSED`, `ENOTFOUND` and the like); the line must start with `Error:`. Only the last 20 events of the last 64 KiB are read.
* **Bob outage handling and alerting.** Every `BOB_UNAVAILABLE` pauses the dispatcher for `bob.outage-pause` (default 15 minutes) and increments `bob_unavailable_streak` in `sync_state`. The "third consecutive occurrence raises an alert" rule of 7.5.1 is the global counter `bob_unavailable_streak` (reset by any `SUCCEEDED` job); the supervisor records it and the `bob_unavailable` event carries `streak`. **Opening the alert issue is not done by the supervisor**: it is handled by the central alerting subsystem (WP3.5 / Phase 4 Gateway), which reads `bob_unavailable_streak`. No `alert_raised` event is written by the supervisor, because that event means that the issue was opened.
* **Bob shapes** are those of section 7.2.2, read from the Bob Shell 2.1.0 source; the fixtures of `src/test/resources/bob-fixtures` follow them and are replaced by real captures in phase 8.
* **`launch` order.** (1) the job must be `QUEUED`, with the request's attempt and `not_before` elapsed, else `NOT_QUEUED`; (2) `createWorktree`, an empty `jobs/<job_id>/` (mode 0700, a leftover is deleted first), `job.json` (validated; absent for `release`) and the feedback files; (3) **one `FULL` transaction**: `QUEUED -> RUNNING` with `started_at`, `lease_until`, `worktree_path`, the `job_started` event and the daily counter; (4) `podman run`, then `container_id` is recorded. A crash between (3) and (4) leaves a `RUNNING` job without a container, which the first tick after the lease turns into `LOST`. If `podman run` fails the container is removed and the job becomes `LOST` (no attempt consumed), which the next tick requeues. A mirror or file system error before (3) leaves the job `QUEUED` and is thrown to the dispatcher.
* **Trusted inputs for the reap come from the daemon's own `job_started` event**, never from files in `/job`: `base_sha` (the commit the workspace was really created at, which also replaces `base_sha` in `job.json`, because the mirror was fetched just before and the tip the dispatcher saw may have moved) and `ci_retriggers_left`. An agent that rewrites `job.json` cannot give itself a CI retrigger or move the base the bundle is checked against.
* **Container.** Name `jchaos-<job_id>`. Mounts: the workspace mounts of `createWorktree`, `/job` read-write, and `/ccache` (`$JCHAOS_HOME/ccache`) read-write **for `author`, `review` and `fix` only** (not `triage`, not `release`). **No skills mount**: the skills are baked into the image at `/opt/jchaos/skills` (section 7.2.2), so a skills change needs a new image tag. Environment: `JOB_KIND`, `JOBS` (= `build_jobs`), and for agent kinds `BOB_MAX_TURNS`, `BOB_MAX_COST` (from `bob.max-turns.<kind>`, `bob.max-cost.<kind>`) and the proxy variables; `RELEASE_VERSION` and `RELEASE_DATE` for `release`. CPUs = `build_jobs`; memory and pids from `limits.*`.
* **Reaping** (`tick`, every `supervisor.interval`, one job at a time under `synchronized`; a failure of one job is logged by class name and leaves that job `RUNNING` for the next tick, so a reap is idempotent): evidence first (`container-stderr.log` and `inspect.json`, written by replacing the file, so a symlink planted in `/job` is not followed), then `result.json` (agent kinds, only on exit 0, at most 1 MiB, read without following links), the schema and `ResultChecker`, then for a `READY` `author` or `fix` result the intake bundle check and the fetch into the mirror (`refs/jchaos/intake/<job_id>`, deleted later with the job directory, section 9), then the classification, then the transition and `podman rm`.
  * `SUCCEEDED`: `FULL` transition with `result_json`, events `job_succeeded` and `result_accepted`, the outage streak is reset, the worktree and intake repository are removed, **the job directory is kept** (logs, `result.json`) for `retention.job-logs` and then deleted by the retention sweep below. The mirror ref `refs/jchaos/intake/<job_id>` of an `author` or `fix` job is kept too, and goes with the job directory.
  * `BOB_UNAVAILABLE`: back to `QUEUED` with the **same** attempt and no `not_before`, event `bob_unavailable`, `dispatch_paused_until` = now + `bob.outage-pause` (ISO-8601 instant), workspace removed.
  * `FAILED`: with attempts left (`attempt < limits.max-attempts`) the same row goes back to `QUEUED` with `attempt + 1`, `not_before` = now + `retry.backoff[min(attempt-1, size-1)]` and the workspace removed; otherwise it becomes `FAILED` with `finished_at` and keeps its worktree and job directory. Events: `job_failed` (`failure_reason`, `exit_code`, `attempt`, `will_retry`, `not_before`) and, for an invalid result or bundle, `result_rejected` with up to 5 `errors`. The errors never repeat a secret (the credential scan reports the kind of match, not the value). Marking the **candidate** `failed` after the last attempt is the dispatcher's job (phase 3).
  * **Timeout.** A running container past `timeout.<kind>` (from the recorded `started_at`) is killed (`podman kill`) and reaped with `TIMEOUT`. A container that ended with a non-zero code after its deadline is also reaped as `TIMEOUT` (this is how a reap that was interrupted after the kill ends).
  * **Lost jobs.** A `RUNNING` job whose container is gone is `LOST` at once; one with no recorded container is `LOST` only after its lease expired. The lease is 6 supervisor intervals and every tick renews it. `LOST` and `INTERRUPTED` jobs are requeued by the same tick with the same attempt, and their worktree, intake repository, job directory and intake ref (the leftover of a reap that was interrupted after the fetch into the mirror) are deleted.
  * **Retention sweep.** A `FAILED` job older than `retention.failed-worktree` loses its worktree, intake repository, job directory and any stale intake ref, and its `worktree_path` is cleared. A `SUCCEEDED` job whose `finished_at` is older than `retention.job-logs` loses its intake ref (`IntakeRepository.deleteMirrorRef`, `author` and `fix` jobs, only while the job directory still exists, so the sweep runs git once per job) and then its job directory. The disk guard's earlier pruning of both (section 9, WP6.3) is not part of WP2.5.
* **Not scheduled.** `ContainerSupervisor.tick()` has no `@Scheduled` trigger: the scheduler is started `halted`, and the loop is owned by the dispatcher of phase 3 (which also decides what to launch). `launch` and `tick` are plain methods, tested directly.
* **Daily statistics** use the UTC date of the clock.
* **Tests.** `ContainerSupervisorTest` (45 tests: real SQLite, real mirror and intake repository on local bare repositories, a scripted fake Podman whose "agent" commits, bundles and writes files into the real directories). End to end with real rootless Podman: `src/e2e/java/jchaos/e2e/PhaseTwoScenariosTest.java` (`./mvnw verify -Pe2e`, needs the stub image, which the test builds when it is missing). It covers success, both limits, both Bob outages, OOM, timeout, invalid, missing and crashing results, retention and the sweep, and the two hostile scenarios (a control first proves that the planted fsmonitor runs under plain git on the host, then the daemon harvests and the marker directory stays empty). **Not covered**: the egress proxy (needs the operator's proxy on the internal network); the test uses an internal network without a proxy, and `CliPodmanClient.checkEgress` is exercised only against fakes.
