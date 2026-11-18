[← Architecture overview](architecture.md)

# 13. Implementation Guide

This guide turns the architecture into a build plan. It fixes the source layout, the build, the way Bob is invoked, the
test strategy, the implementation phases with their acceptance criteria, and the manual stage-mode acceptance
procedure. Anything not decided here is decided by the section of the architecture that owns the topic. Items that are
still open are in [`plan.md`](plan.md).

## 13.1 Repository layout (`jchaos` branch)

```
chaos/
  docs/                          these documents (architecture.md, architecture/, implementation.md, plan.md)
  skills/                        chaos-job-contract, triage-patch, backport-author, backport-reviewer
  scripts/
    agent-entrypoint.sh          container entrypoint for triage, author, review, fix
    release.sh                   container entrypoint for release (no Bob, no secret)
  docker/
    Dockerfile.agent             jchaos-agent image
    prompts/<kind>.md            fixed prompt templates: triage, author, review, fix
  daemon/                        the single Maven module (jchaosd + chaosctl)
    pom.xml
    src/main/java/jchaos/...
    src/main/resources/{application.properties,db/migration/V*.sql}
    src/test/java/jchaos/...
    src/e2e/...                  opt-in end-to-end tests (profile e2e)
```

`chaos/daemon/` is one Maven module with groupId `io.github.jiekang.jchaos`, artifactId `jchaos-daemon`, and Java
package root `jchaos`. It builds **one** Quarkus `fast-jar`. The daemon starts from `quarkus-run.jar`, and `chaosctl`
is a second entry point in the same jar (Picocli command mode, selected by a `chaosctl` wrapper script that passes the
command-mode main class). The `jchaos` branch has no `.github/workflows` ([section 2.1](architecture.md#21-branch-model)).

### 13.1.1 Java package layout

| Package | Contents | Architecture reference |
|---------|----------|------------------------|
| `jchaos.config` | `ChaosConfig` (`@ConfigMapping(prefix = "chaos")`), mode enum | [10.1](architecture/configuration-and-operations.md#101-chaosproperties-defaults) |
| `jchaos.store` | `StateStore` (single writer thread, read connections), Flyway migrations (`V1__schema.sql` is the DDL of [14.1](architecture/data-formats.md#141-sqlite-schema-migration-v1__schemasql)), DAOs for `candidates`, `candidate_prerequisites`, `jobs`, `ci_runs`, `events`, `daily_stats`, `sync_state` | [4.5](architecture/state-model.md#45-sqlite-schema-logical), [14](architecture/data-formats.md) |
| `jchaos.scan` | `DailyScheduler`, upstream ingest from `openjdk/jdk`, candidate creation | [6](architecture/daily-scan.md) |
| `jchaos.watch` | `LedgerWatcher`, trigger evaluation T1 to T13 (pure functions of state, T9 and T13 also of the release schedule and the clock), the prerequisite graph (blocking, promotion, cascade, depth and cycle checks, [5.3.1](architecture/jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)) | [4.4](architecture/state-model.md#44-watch-cycle-every-60-s), [5](architecture/jobs-and-scheduling.md) |
| `jchaos.dispatch` | `Dispatcher`, dispatch rules, open-PR ceiling, triage slot limit, pause | [5.3](architecture/jobs-and-scheduling.md#53-dispatch-rules) |
| `jchaos.supervisor` | `ContainerSupervisor`, failure classification, attempt accounting, `result.json` validation, `bob.jsonl` inspection | [7.5](architecture/agent-containers.md#75-container-failure-modes-and-crash-recovery-policies) |
| `jchaos.gate` | `MergeGate` (strict G1 to G5, no baseline), merge train, CI run lookup, `CI_UNRELATED` retrigger commits | [8.3](architecture/pull-request-lifecycle.md#83-review-and-the-merge-gate) |
| `jchaos.github` | `GitHubGateway` (REST client, ref allowlist, pacing, stage-mode refusal), DTOs | [3.2](architecture/daemon-design.md#32-components), [11](architecture/security-model.md#11-security-model) |
| `jchaos.git` | `ProcessRunner`, `MirrorManager`, worktree provisioning, disk guard | [9](architecture/workspaces-and-git.md) |
| `jchaos.podman` | Container launch arguments, inspect, kill, rm (through `ProcessRunner`) | [7.2](architecture/agent-containers.md#72-container-contract) |
| `jchaos.release` | Release orchestration: `release.schedule` parsing and due-date rule, version-bump PR (T13), branch, `release` job, tag, tag message, `[chaos] Release` issue | [5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging) |
| `jchaos.recovery` | Startup recovery pass and reboot detection | [3.4](architecture/daemon-design.md#34-crash-and-reboot-recovery) |
| `jchaos.ops` | Command files, `PAUSE` handling, alerting, daily report, log redaction filter, backups | [12](architecture/observability.md#12-observability) |
| `jchaos.cli` | `chaosctl` commands (Picocli): `status`, `jobs`, `pause`, `resume`, `scan-now`, `cancel`, `release-retry`, `gc`, `doctor` (including the `master` seed check). Command files follow [14.4](architecture/data-formats.md#144-operator-command-files) | [10.2](architecture/configuration-and-operations.md#102-deployment) |
| `jchaos.result` | `result.json` and `job.json` models and validators (schema files `chaos/skills/chaos-job-contract/result.schema.json` and `job.schema.json`, copied onto the classpath at build time), plus the checks the schemas cannot express ([14.3](architecture/data-formats.md#143-agent-job-input-and-result)) | [7.3](architecture/agent-containers.md#73-resultjson-contract) |

Rules that apply to all packages: components talk to GitHub only through `GitHubGateway`; they write to SQLite only
through `StateStore`; they run `git` and `podman` only through `ProcessRunner`; and every external call has an explicit
timeout.

## 13.2 Build

* **Tooling.** Maven with the Maven Wrapper checked in under `chaos/daemon/`. Java 21 is the language level
  (`maven.compiler.release=21`). Quarkus is the **latest stable release at implementation time**, pinned through the
  Quarkus platform BOM in `dependencyManagement`, together with the latest stable release of every other dependency
  below (checked for maintenance and known vulnerabilities before the pin, per the security rules). The versions are
  recorded in `pom.xml` and nowhere else in the docs.
* **Quarkus extensions** (from [section 3.1.1](architecture/daemon-design.md#311-quarkus-building-blocks)):
  `quarkus-scheduler`, `quarkus-rest-client-jackson`, `quarkus-picocli`, `quarkus-logging-json`, `quarkus-arc`
  (included), `quarkus-config-yaml` is **not** used (properties only).
* **Other dependencies:** `org.xerial:sqlite-jdbc`, `org.flywaydb:flyway-core`, a JSON Schema validator
  (`com.networknt:json-schema-validator`, draft 2020-12). Test scope: JUnit 5 (`quarkus-junit5`), AssertJ, WireMock,
  Awaitility.
* **Fixed settings** in `src/main/resources/application.properties`: `quarkus.package.jar.type=fast-jar`,
  `quarkus.http.host-enabled=false`, `quarkus.scheduler.start-mode=halted`, `quarkus.virtual-threads.enabled=true`, JSON
  logging on. `chaos.*` operator settings are not set there except for non-secret defaults that match
  [section 10.1](architecture/configuration-and-operations.md#101-chaosproperties-defaults).
* **Commands.**
  * `./mvnw -f chaos/daemon/pom.xml verify` builds and runs unit tests.
  * `./mvnw -f chaos/daemon/pom.xml verify -Pe2e` also runs the e2e tests ([section 13.4](#134-test-strategy)).
  * Output: `chaos/daemon/target/quarkus-app/` (the fast-jar), copied by the operator to `$JCHAOS_HOME/app/`.
  * Agent image: `podman build -f chaos/docker/Dockerfile.agent -t jchaos-agent:<version> chaos/`.
* **Dependency hygiene.** `mvn dependency:tree` and an OWASP-style vulnerability scan are part of the build checklist
  before each deployment. A lockfile equivalent is the pinned BOM plus explicit versions.

## 13.3 Agent invocation

### 13.3.1 Entrypoint (`chaos/scripts/agent-entrypoint.sh`)

Runs inside the container as UID 1001, in `/workspace`. In order:

1. `set -euo pipefail`. Read `JOB_KIND` and the Bob caps (`BOB_MAX_TURNS`, `BOB_MAX_COST`), which the daemon passes as
   non-secret environment variables from `bob.max-turns.<kind>` and `bob.max-cost.<kind>`. Refuse to start if
   `BOB_API_KEY` is empty.
2. Create `~/.bob/skills` as a symlink to `/opt/chaos/skills` (`HOME=/home/agent` is a tmpfs).
3. Select `/opt/chaos/prompts/${JOB_KIND}.md` and fail if it does not exist.
4. Run `bob run --mode agent --trust --accept-license --format stream-json --max-turns "$BOB_MAX_TURNS" --max-cost "$BOB_MAX_COST" < /opt/chaos/prompts/${JOB_KIND}.md > /job/bob.jsonl`, with stderr to `/job/agent.log`.
5. Exit with Bob's exit code. The entrypoint writes no `result.json`. Only the agent does, and the daemon validates it.

The entrypoint never prints the key and never passes it on a command line (the key is read by Bob from `BOB_API_KEY`).

### 13.3.2 Prompt templates (`chaos/docker/prompts/<kind>.md`)

Fixed text, identical for every job of a kind, with **no candidate-derived text**. Each template names the skill to
follow (`triage-patch`, `backport-author`, `backport-reviewer`; `fix` uses `backport-author` with `fix-mode.md`),
tells the agent to read `chaos-job-contract` first, points at `/job/job.json` for the job input, states the kind, and
repeats the one-line completion rule: write a valid `/job/result.json`, or exit non-zero.

### 13.3.3 `release.sh`

Runs against the detached worktree of the release branch at `base_sha`, with no Bob and no secret. It first checks that
`DEFAULT_VERSION_UPDATE` and `DEFAULT_VERSION_DATE` in `make/autoconf/version-numbers` equal the scheduled version and date
(failure reason `VERSION_MISMATCH`, passed in as `RELEASE_VERSION` and `RELEASE_DATE`), then runs `configure` and
`make images` and checks the built `java -version` output against the scheduled release version. It writes everything to
`/job/release.log`, and exits 0 on pass and non-zero on failure (the first line of the log is `RESULT: PASS` or
`RESULT: FAIL <reason code>`, which the daemon copies into the failure issue). The daemon tags the release only if the exit code and the
CI run both pass ([section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging)).

### 13.3.4 Daemon-side launch

`jchaos.podman` assembles the `podman run` arguments exactly as listed in
[section 7.2](architecture/agent-containers.md#72-container-contract): mounts, `--userns=keep-id`, `--read-only`,
tmpfs, `--cap-drop=ALL`, `--security-opt=no-new-privileges`, limits, labels, and a single environment variable
(`BOB_API_KEY`, passed with `--env BOB_API_KEY` so that the value comes from the daemon's environment and is not on the
command line or in `podman inspect` output). `release` containers receive no secret. The supervisor writes `job.json`
into `jobs/<job_id>/` before launch (validated against `job.schema.json`, with `upstream_commits` recomputed from the
mirror, `test_targets` taken from the latest `author` or `fix` result for a `review`, and `ci_retriggers_left` for a `fix`)
and reads `result.json` from the same directory after exit. A `review` container runs a ccache build, so it uses the same
CPU, memory, and `/ccache` limits as `author`.

## 13.4 Test strategy

| Level | Scope | Tools | When it runs |
|-------|-------|-------|--------------|
| Unit | Pure decision logic (triggers, dispatch rules, failure classification, release schedule and due rules, version-bump edit, prerequisite graph (blocking, promotion, cascade, depth 5, cycles, commit verification and `git log --grep` fallback), `CI_UNRELATED` retrigger limit, `upstream_commits` listing, label and status mapping), `StateStore` against a temporary SQLite file, `result.json` and `job.json` validation against the schemas (including the cases of the schemas in [14.3](architecture/data-formats.md#143-agent-job-input-and-result)), command-file handling, `GitHubGateway` against WireMock (ref allowlist, stage-mode refusal, pacing, conditional requests, rate limits), `ProcessRunner` against fake `git` and `podman` scripts | JUnit 5, WireMock, fake executables on `PATH` | Every build (`verify`) |
| Recovery | Kill-and-restart scenarios: each reconciliation case of [section 3.4.4](architecture/daemon-design.md#344-github-reconciliation-cases), `boot_id` mismatch, crash between each pair of steps of the push, PR, and merge sequences | Same fakes, state seeded in SQLite, daemon beans started in-process | Every build |
| End-to-end | A real daemon process, a real rootless Podman, a local bare git repository standing in for upstream and for the target repo's remote, WireMock standing in for the GitHub API, and a **stub `bob`** installed in a test image that writes canned `bob.jsonl` and `result.json` per scenario (success, `LIMIT_REACHED`, auth error, outage, schema-invalid result, OOM, timeout) | Maven profile `e2e`, requires Podman | On demand and before a release of the daemon |
| Manual stage smoke | A real Bob key and the real repository in stage mode, as described in [section 13.6](#136-stage-mode-acceptance-procedure) | Operator | Before the first promotion, and after any change to skills or prompts |

Unit and recovery tests must pass with no network, no Podman, and no secret. There is no automated test against the real
GitHub API or the real Bob service.

## 13.5 Implementation phases

Each phase ends with its acceptance criteria met and `verify` green. Later phases never break the criteria of earlier
ones.

| Phase | Deliverable | Acceptance criteria |
|-------|-------------|---------------------|
| 1. Skeleton | Maven module, `application.properties`, `ChaosConfig`, startup lock, `StateStore` with migration V1 (the DDL of [14.1](architecture/data-formats.md#141-sqlite-schema-migration-v1__schemasql)), JSON logging with redaction, `chaosctl status` and `doctor` (read-only, including the `master` seed check) | Daemon starts, refuses a second instance, fails the boot on a missing or invalid key, creates the schema (the DDL applies cleanly on SQLite), and logs no secret. `chaosctl status` prints the mode and last heartbeat |
| 2. Git and containers | `ProcessRunner`, `MirrorManager`, worktree provisioning, `podman` launch, `ContainerSupervisor`, `result.json` validation, failure classification, attempt accounting | With the stub `bob` image: success, `LIMIT_REACHED`, `BOB_UNAVAILABLE` (no attempt consumed, dispatcher paused 15 min), OOM, timeout, and invalid result are each classified as specified in [7.5](architecture/agent-containers.md#75-container-failure-modes-and-crash-recovery-policies). Worktrees are removed after a retry and kept 3 days after a failure |
| 3. Stage mode | `GitHubGateway` (reads, ledger writes, pacing, refusal of everything else), `DailyScheduler`, ingest, candidate and `triage` job creation, `LedgerWatcher` for T1 and T10, publication of candidate issues, the `[chaos] Control` and `[chaos] Daily scan` issues, command files, `PAUSE`, daily report, alerting | End-to-end: a scan over a fixture upstream creates one candidate per commit, every commit gets a `triage` job, verdicts and `security` flags are published, `backport-skip` and `backport-accept` work, no write other than ledger writes reaches the (WireMock) GitHub, and `stage_blocked` is zero in a normal run |
| 4. Production pipeline | Triggers T2 to T8, T11, and T12, `author`, `review`, and `fix` dispatch, PR opening, review posting, `MergeGate` (strict), merge train, `CI_UNRELATED` retrigger, prerequisite sequencing and auto-discovery, multi-commit `upstream_commits`, squash-merge message, open-PR ceiling, `cpu-security` priority, stale-PR closure, promotion from `staged` | End-to-end against WireMock: a candidate goes from `queued` to `merged` through author, review, gate, and squash merge with the specified message. Rejection, `REQUEST_CHANGES` with a fix, `CANNOT_BACKPORT`, exhausted attempts, and a failing CI gate each end in the specified terminal state. A `CANNOT_BACKPORT` with prerequisites blocks the candidate, backports the prerequisite first, and re-queues the author without consuming an attempt. A flaky CI failure ends in `CI_UNRELATED`, an empty retrigger commit, and a later merge, with at most 2 retriggers. A cycle or depth over 5 fails the candidate |
| 5. Release | Release schedule and due rule (latest due date only, `missed` entries), version-bump PR (T13, `release-prep/*`), T9, `jchaos.release`, release branch, `release` job, tag, tag message, `[chaos] Release` issue | A due schedule entry produces one release branch at `base_sha`, and, only when the release job and the CI run both pass, one tag, a correct tag message (first 50 merged backports since the previous release, then "and N more"), and the report issue. A failing release job or CI run produces the branch, no tag, and a `[chaos] Release Failure` issue. Several due entries produce one release and the rest are `missed`. A conflicting existing branch or tag raises an alert and creates nothing. The bump PR is opened `release.version-bump-days` before the date, is skipped when the tree already carries the version, and a missing bump yields `VERSION_MISMATCH`. `release-retry` after a human fix cuts a new branch and tags |
| 6. Recovery hardening | Full recovery pass ([3.4.3](architecture/daemon-design.md#343-recovery-pass)), reboot detection, graceful shutdown with `INTERRUPTED` requeue, backups, disk guard | The recovery tests pass, and killing the daemon at random points during an end-to-end run and restarting it ends with no duplicate GitHub object and the same final state as an uninterrupted run |
| 7. Agent assets | `Dockerfile.agent`, prompt templates, `agent-entrypoint.sh`, `release.sh`, skill review against a real Bob run | The image builds from the UBI minimal base, runs as UID 1001 with a read-only root, and a manual run of each kind in the container produces a schema-valid `result.json`. Open items in [`plan.md`](plan.md) that concern the image are closed |
| 8. Acceptance | The manual stage smoke of [13.6](#136-stage-mode-acceptance-procedure), then promotion | The stage procedure passes. Production acceptance is the success criterion of [section 1.1](architecture.md#11-purpose-goals-and-non-goals) |

Phases 7 and 8 need a real Bob key, and phase 8 needs the repository settings of
[section 10.2](architecture/configuration-and-operations.md#102-deployment) and the repository content questions of
[`plan.md`](plan.md) resolved. Phases 1 to 6 do not.

## 13.6 Stage-mode acceptance procedure

Run by the operator with a real `BOB_API_KEY` and a real `GITHUB_API_KEY` (fine-grained, scoped to
`jiekang/jchaos` only), `chaos.mode=stage`, and a small `scan.since` (for example 3 days) so the first scan is small.

1. `chaosctl doctor` passes: Podman, image, sizing, disk, token scopes, clock.
2. `chaosctl scan-now`. Within the scan: the `[chaos] Control` and `[chaos] Daily scan` issues exist, one candidate issue
   exists per upstream commit in the window, and each has a `triage` job.
3. Wait for all triage jobs to end. Every candidate has a verdict (`ACCEPT` as `staged`, or `EXCLUDE` as `excluded`),
   a `security` flag, and a rationale in its issue. No candidate is stuck `queued` or `triaging` for longer than the
   `triage` timeout times `limits.max-attempts`.
4. Read at least 10 verdicts against the actual commits. Check that `ACCEPT` and `EXCLUDE` are plausible for JDK 11, and
   that obviously security-relevant commits are flagged. Record the cost and turns of the triage jobs
   (`bob.jsonl`) and adjust `bob.max-turns.triage` and `bob.max-cost.triage` if any job hit a limit.
5. Apply `backport-skip` to one staged candidate and `backport-accept` to one excluded candidate. Within two watch cycles
   the statuses become `skipped` and `staged`.
6. Kill the daemon (`kill -9`) during a triage job and restart it. The recovery pass completes, the job is requeued or
   harvested, and there is no duplicate issue.
7. `chaosctl pause`, then `resume`. No new triage job starts while paused, and the running one finishes.
8. Check the `events` table: `stage_blocked` is zero, and the GitHub audit shows no push, PR, ref, or tag created by the
   token.
9. Check the daily report issue comment and that no log contains either key.
10. Check the open items of [`plan.md`](plan.md) that stage mode can settle (Bob error signatures, Bob caps, triage
    worktree cost, issue-creation rate limit) and update the architecture with the findings.

Promotion to production is allowed only after all steps pass and the production-only prerequisites of
[section 10.2](architecture/configuration-and-operations.md#102-deployment) are done (repository settings, content of
`master`, CI gate checks from [`plan.md`](plan.md)).
