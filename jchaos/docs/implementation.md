[← Architecture overview](architecture.md)

# 13. Implementation Guide and Plan

This document is the authoritative implementation specification and execution plan for building `jchaos`. It fixes
the repository layout, the build system, agent invocation contracts, testing strategy, Bob orchestration model,
agent rules, work packages (WPs), phase gates, stage-mode acceptance procedure, and risk fallbacks. Anything not
decided here is decided by the corresponding architecture document. Unresolved external items are tracked in
[`plan.md`](plan.md).

---

## 13.1 Repository layout (`jchaos` branch)

```
jchaos/
  docs/                          these documents (architecture.md, architecture/, implementation.md, plan.md)
  skills/                        jchaos-job-contract, triage-patch, backport-author, backport-reviewer
  scripts/
    agent-entrypoint.sh          container entrypoint for triage, author, review, fix
    release.sh                   container entrypoint for release (no Bob, no secret)
  docker/
    Dockerfile.agent             jchaos-agent image
    prompts/<kind>.md            fixed prompt templates: triage, author, review, fix
  bobshell/                      local Bob Shell install copied into the image (untracked, in .gitignore, never committed)
  daemon/                        the single Maven module (jchaosd + jchaosctl)
    pom.xml
    src/main/java/jchaos/...
    src/main/resources/{application.properties,db/migration/V*.sql}
    src/test/java/jchaos/...
    src/e2e/...                  opt-in end-to-end tests (profile e2e)
```

`jchaos/daemon/` is one Maven module with groupId `io.github.jiekang.jchaos`, artifactId `jchaos-daemon`, and Java
package root `jchaos`. It builds **one** Quarkus `fast-jar`. The daemon starts from `quarkus-run.jar`, and `jchaosctl`
is a second entry point in the same jar (Picocli command mode, selected by a `jchaosctl` wrapper script that passes the
command-mode main class). The `jchaos` branch has no `.github/workflows` ([section 2.1](architecture.md#21-branch-model)).

### 13.1.1 Java package layout

| Package | Contents | Architecture reference |
|---------|----------|------------------------|
| `jchaos.config` | `JchaosConfig` (`@ConfigMapping(prefix = "jchaos")`), mode enum, `PrivateFiles` (0700/0600 helpers) | [10.1](architecture/configuration-and-operations.md#101-jchaosproperties-defaults) |
| `jchaos.model` | Shared enums (`CandidateStatus`, `JobKind`, `JobState`, `TriageVerdict`, and the like) and `Ulid`, used by `store`, `github`, and the packages above them | [4.2.1](architecture/state-model.md#421-candidate-status), [4.5](architecture/state-model.md#45-sqlite-schema-logical) |
| `jchaos.store` | `StateStore` (single writer thread, read connections), Flyway migrations (`V1__schema.sql` is the DDL of [14.1](architecture/data-formats.md#141-sqlite-schema-migration-v1__schemasql)), DAOs for `candidates`, `candidate_prerequisites`, `jobs`, `ci_runs`, `events`, `daily_stats`, `sync_state` | [4.5](architecture/state-model.md#45-sqlite-schema-logical), [14](architecture/data-formats.md) |
| `jchaos.scan` | `DailyScheduler`, upstream ingest from `openjdk/jdk`, candidate creation | [6](architecture/daily-scan.md) |
| `jchaos.watch` | `LedgerWatcher`, trigger evaluation T1 to T14 (pure functions of state, T9 and T13 also of the release schedule and the clock), the prerequisite graph (blocking, promotion, cascade, depth and cycle checks, [5.3.1](architecture/jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)) | [4.4](architecture/state-model.md#44-watch-cycle-every-60-s), [5](architecture/jobs-and-scheduling.md) |
| `jchaos.publish` | `Publisher`, `LabelMirror`, `Templates` (all published text), and the `PublicationLoop` that calls them: candidate issues, labels, the daily scan summary, the daily report ([4.4.1](architecture/state-model.md#441-publication-pass)) | [4.2](architecture/state-model.md#42-one-issue-per-candidate), [4.3](architecture/state-model.md#43-label-vocabulary), [6](architecture/daily-scan.md) |
| `jchaos.dispatch` | `Dispatcher`, dispatch rules, open-PR ceiling, triage slot limit, pause | [5.3](architecture/jobs-and-scheduling.md#53-dispatch-rules) |
| `jchaos.supervisor` | `ContainerSupervisor`, failure classification, attempt accounting, `result.json` validation, `bob.jsonl` inspection | [7.5](architecture/agent-containers.md#75-container-failure-modes-and-crash-recovery-policies) |
| `jchaos.gate` | `MergeGate` (strict G1 to G5, no baseline), merge train, CI run lookup, `CI_UNRELATED` retrigger commits | [8.3](architecture/pull-request-lifecycle.md#83-review-and-the-merge-gate) |
| `jchaos.github` | `GitHubGateway` (REST client, ref allowlist, pacing, stage-mode refusal), DTOs | [3.2](architecture/daemon-design.md#32-components), [11](architecture/security-model.md#11-security-model) |
| `jchaos.git` | `ProcessRunner`, `GitCommand` (hardened git factory), `MirrorManager`, worktree provisioning, `IntakeRepository`, safe delete, disk guard | [9](architecture/workspaces-and-git.md) |
| `jchaos.podman` | Container launch arguments, inspect, kill, rm (through `ProcessRunner`) | [7.2](architecture/agent-containers.md#72-container-contract) |
| `jchaos.release` | Release orchestration: `release.schedule` parsing and due-date rule, version-bump PR (T13), branch, `release` job, tag, tag message, `[jchaos] Release` issue | [5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging) |
| `jchaos.recovery` | Startup recovery pass and reboot detection | [3.4](architecture/daemon-design.md#34-crash-and-reboot-recovery) |
| `jchaos.ops` | Command files, `PAUSE` handling, alerting, daily report, log redaction filter, log retention (`LogRetention`), `PermissionsCheck`, backups | [12](architecture/observability.md#12-observability) |
| `jchaos.cli` | `jchaosctl` commands (Picocli): `status`, `jobs`, `pause`, `resume`, `scan-now`, `cancel`, `release-verify`, `gc`, `doctor` (including the `master` seed check, the proxy and network check, and the label check). Command files follow [14.4](architecture/data-formats.md#144-operator-command-files) | [10.2](architecture/configuration-and-operations.md#102-deployment) |
| `jchaos.result` | `result.json` and `job.json` models and validators (schema files `jchaos/skills/jchaos-job-contract/result.schema.json` and `job.schema.json`, copied onto the classpath at build time), plus the checks the schemas cannot express ([14.3](architecture/data-formats.md#143-agent-job-input-and-result)) | [7.3](architecture/agent-containers.md#73-resultjson-contract) |

Rules that apply to all packages: components talk to GitHub only through `GitHubGateway`; they write to SQLite only
through `StateStore`; they run `git` and `podman` only through `ProcessRunner`; and every external call has an explicit
timeout.

---

## 13.2 Build

* **Tooling.** Maven with the Maven Wrapper checked in under `jchaos/daemon/`. Java 25 (LTS) is the language level
  (`maven.compiler.release=25`). Quarkus is the **latest stable release at implementation time**, pinned through the
  Quarkus platform BOM in `dependencyManagement`, together with the latest stable release of every other dependency
  below (checked for maintenance and known vulnerabilities before the pin, per the security rules). The versions are
  recorded in `pom.xml` and nowhere else in the docs.
* **Quarkus extensions** (from [section 3.1.1](architecture/daemon-design.md#311-quarkus-building-blocks)):
  `quarkus-scheduler`, `quarkus-rest-client-jackson`, `quarkus-picocli`, `quarkus-logging-json`, `quarkus-arc`
  (included), `quarkus-config-yaml` is **not** used (properties only).
* **Other dependencies:** `org.xerial:sqlite-jdbc`, `org.flywaydb:flyway-core`, a JSON Schema validator
  (`com.networknt:json-schema-validator`, draft 2020-12). Test scope: JUnit 5 (`quarkus-junit`), AssertJ, WireMock,
  Awaitility.
* **Fixed settings** in `src/main/resources/application.properties`: `quarkus.package.jar.type=fast-jar`,
  `quarkus.scheduler.start-mode=halted`, `quarkus.virtual-threads.enabled=true`, JSON
  logging on. No HTTP extension is on the classpath, so the daemon has no listener (and `quarkus.http.host-enabled` is
  not set, since it would only be an unrecognized key); a boot test asserts that the HTTP configuration class is
  absent. `jchaos.*` operator settings are not set there except for non-secret defaults that match
  [section 10.1](architecture/configuration-and-operations.md#101-jchaosproperties-defaults).
* **Commands.** Run them from `jchaos/daemon/`, where the wrapper lives.
  * `cd jchaos/daemon && ./mvnw verify` builds and runs unit tests.
  * `cd jchaos/daemon && ./mvnw verify -Pe2e` also runs the e2e tests ([section 13.4](#134-test-strategy)).
  * Output: `jchaos/daemon/target/quarkus-app/` (the fast-jar), copied by the operator to `$JCHAOS_HOME/app/`.
  * Agent image: first place the Bob Shell install in `jchaos/bobshell/`, then
    `podman build -f jchaos/docker/Dockerfile.agent -t jchaos-agent:<version> jchaos/`. The build fails clearly when
    `jchaos/bobshell/` is missing, and `<version>` includes the Bob Shell version ([section 7.1](architecture/agent-containers.md#71-image)).
* **Dependency hygiene.** `mvn dependency:tree` is part of the build checklist. A lockfile equivalent is the pinned BOM
  plus explicit versions plus the enforcer `dependencyConvergence` rule. The vulnerability scan is a gate step, not part
  of the build (the build stays offline): after `verify`, run `jchaos/scripts/scan-deps.sh` (Trivy over
  `target/quarkus-app`; it exits 1 on a HIGH or CRITICAL finding). Trivy is the accepted equivalent of the Mend scan that
  the security rules name. Handling: CRITICAL fixed or mitigated within 24 hours, HIGH within 30 days, MEDIUM at the next
  release cycle (90 days), each recorded in `PROGRESS.md` with a due date.

---

## 13.3 Agent invocation

### 13.3.1 Entrypoint (`jchaos/scripts/agent-entrypoint.sh`)

Runs inside the container as UID 1001, in `/workspace` (the parent of `/workspace/jdk`, `/workspace/job`, `/workspace/ccache` and `/workspace/skills`, so that Bob can reach every file it needs). In order:

1. `set -euo pipefail`. Read `JOB_KIND` and the Bob caps (`BOB_MAX_TURNS`, `BOB_MAX_COST`), which the daemon passes as
   non-secret environment variables from `bob.max-turns.<kind>` and `bob.max-cost.<kind>`. Refuse to start if
   `BOB_API_KEY` is empty.
2. Create `~/.bob/skills` as a symlink to `/workspace/skills` (`HOME=/home/agent` is a tmpfs).
3. Select `/opt/jchaos/prompts/${JOB_KIND}.md` and fail if it does not exist.
4. Run `bob run --mode agent --trust --accept-license --format stream-json --max-turns "$BOB_MAX_TURNS" --max-cost "$BOB_MAX_COST" < /opt/jchaos/prompts/${JOB_KIND}.md > /workspace/job/bob.jsonl`, with stderr appended to `/workspace/job/agent.log` and also copied to the container's stderr (the supervisor classifies Bob's authentication and outage errors from it, which Bob prints only on stderr).
5. Exit with Bob's exit code. The entrypoint writes no `result.json`. Only the agent does, and the daemon validates it.

The entrypoint never prints the key and never passes it on a command line (the key is read by Bob from `BOB_API_KEY`).

### 13.3.2 Prompt templates (`jchaos/docker/prompts/<kind>.md`)

Fixed text, identical for every job of a kind, with **no candidate-derived text**. Each template names the skill to
follow (`triage-patch`, `backport-author`, `backport-reviewer`; `fix` uses `backport-author` with `fix-mode.md`),
tells the agent to read `jchaos-job-contract` first, points at `/workspace/job/job.json` for the job input, states the kind, and
repeats the one-line completion rule: write a valid `/workspace/job/result.json`, or exit non-zero.

### 13.3.3 `release.sh`

Runs against the detached worktree of the release branch at `base_sha`, with no Bob and no secret. It first checks that
`DEFAULT_VERSION_UPDATE` and `DEFAULT_VERSION_DATE` in `make/autoconf/version-numbers` equal the scheduled version and date
(failure reason `VERSION_MISMATCH`, passed in as `RELEASE_VERSION` and `RELEASE_DATE`), then runs `configure` and
`make images` and checks the built `java -version` output against the scheduled release version. The check reads the
**first line** of `java -version` of the single `build/*/images/jdk/bin/java`, takes the quoted version (`openjdk version
"11.0.34" 2027-01-19` gives `11.0.34`), drops everything from the first `-` or `+` on (`-internal`, `+<build>`), and
requires an **exact match** with `RELEASE_VERSION` (the scheduled version from `release.schedule`, so `11.0.3` and
`11.0.34.1` do not match `11.0.34`); failure reason `JAVA_VERSION_MISMATCH`. The date, the vendor string and the
`java.version` property are not compared (owner decision, 2026-12-03). It writes everything to
`/workspace/job/release.log`, and exits 0 on pass and non-zero on failure (the first line of the log is `RESULT: PASS` or
`RESULT: FAIL <reason code>`, which the daemon copies into the failure issue). The daemon tags the release only if the exit code and the
CI run both pass ([section 5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging)).

### 13.3.4 Daemon-side launch

`jchaos.podman` assembles the `podman run` arguments exactly as listed in
[section 7.2](architecture/agent-containers.md#72-container-contract): mounts (each with the `z` option), `--userns=keep-id:uid=1001,gid=1001`, `--read-only`,
tmpfs, `--cap-drop=ALL`, `--security-opt=no-new-privileges`, limits, labels, `--network <network.name>` (`--network none` for `release`, which also gets no `HTTPS_PROXY`), the non-secret `HTTPS_PROXY` / `https_proxy` (= `proxy.url`), and a single secret environment variable
(`BOB_API_KEY`, passed with `--env BOB_API_KEY` so that the value comes from the daemon's environment and is not on the
command line). **It is visible in `podman inspect` output** (`Config.Env`), so the client removes it from the JSON it saves
as `inspect.json` and masks it in saved logs (see [section 7.2.1](architecture/agent-containers.md#721-implementation-notes-and-deviations-wp22-jchaospodmanclipodmanclient)). `release` containers receive no secret. The supervisor writes `job.json`
into `jobs/<job_id>/` before launch (validated against `job.schema.json`; `base_sha` is the commit the workspace was created at, see [section 7.5.4](architecture/agent-containers.md#754-implementation-notes-and-deviations-wp24-and-wp25-jchaossupervisor), with `upstream_commit` taken from the candidate row,
`test_targets` taken from the latest `author` or `fix` result for a `review`, and `ci_retriggers_left` for a `fix`)
and reads `result.json` from the same directory after exit. A `review` container runs a ccache build, so it uses the same
CPU, memory, and `/workspace/ccache` limits as `author`.

---

## 13.4 Test strategy

| Level | Scope | Tools | When it runs |
|-------|-------|-------|--------------|
| Unit | Pure decision logic (triggers, dispatch rules, failure classification, release schedule and due rules, version-bump edit, prerequisite graph (blocking, promotion, cascade, `limits.max-prerequisite-depth`, cycles, commit verification and `git log --grep` fallback), `CI_UNRELATED` retrigger limit, `duplicate_bug_commit` handling, label and status mapping), `StateStore` against a temporary SQLite file, `result.json` and `job.json` validation against the schemas (including the cases of the schemas in [14.3](architecture/data-formats.md#143-agent-job-input-and-result)), command-file handling, `GitHubGateway` against WireMock (ref allowlist, stage-mode refusal, pacing, conditional requests, rate limits), `ProcessRunner` against fake `git` and `podman` scripts | JUnit 5, WireMock, fake executables on `PATH` | Every build (`verify`) |
| Recovery | Kill-and-restart scenarios: each reconciliation case of [section 3.4.4](architecture/daemon-design.md#344-github-reconciliation-cases), `boot_id` mismatch, crash between each pair of steps of the push, PR, and merge sequences | Same fakes, state seeded in SQLite, daemon beans started in-process | Every build |
| End-to-end | A real daemon process, a real rootless Podman, a local bare git repository standing in for upstream and for the target repo's remote, WireMock standing in for the GitHub API, and a **stub `bob`** installed in a test image that writes canned `bob.jsonl` and `result.json` per scenario (success, `LIMIT_REACHED`, auth error, outage, schema-invalid result, OOM, timeout) | Maven profile `e2e`, requires Podman | On demand and before a release of the daemon |
| Manual stage smoke | A real Bob key and the real repository in stage mode, as described in [section 13.8](#138-stage-mode-acceptance-procedure) | Operator | Before the first promotion, and after any change to skills or prompts |

Unit and recovery tests must pass with no network, no Podman, and no secret. There is no automated test against the real
GitHub API or the real Bob service.

---

## 13.5 Bob orchestration model and agent discipline

### 13.5.1 Review findings shaping the plan

| # | Finding | Consequence in this plan |
|---|---------|--------------------------|
| 1 | The e2e tests of phase 2 need a **stub `bob` image**, but `Dockerfile.agent` is phase 7 | The stub image, `agent-entrypoint.sh`, and prompt templates are pulled forward into phase 2 (WP2.3). Phase 7 hardens them against the real Bob |
| 2 | Phase 4 holds about half of the system | It is split into seven WPs (4.1 to 4.7) with a frozen `GitHubGateway` interface |
| 3 | Phase 6 recovery depends on the **intent-first** discipline ([3.4.5](architecture/daemon-design.md#345-supporting-requirements)) in code written in phases 3 to 5 | Intent events and idempotent GitHub lookups are a rule for every WP from phase 3 on, not a phase 6 retrofit |
| 4 | Issue, PR, and release markers (`<!-- jchaos:v1 ... -->`) are parsed by recovery, but their exact format is not specified | WP1.1 defines one `Markers` class with golden tests. Every other WP uses it |
| 5 | Text templates (issue body, PR body, daily summary, tag message, `jchaosctl` output) are left to the implementer ([14](architecture/data-formats.md)) | WP3.5 owns all templates, with golden-file tests |
| 6 | The Bob error signatures are unknown until a real run ([`plan.md`](plan.md) section 2) | Classification sits behind `BobOutcomeClassifier` and is fixture driven (WP2.4). Fixtures are replaced in phase 8 |
| 7 | The release job can be built early: schedule parsing, due rule, version bump, and `release.sh` are pure or standalone | Those parts of phase 5 (WP5.1, WP5.2, WP5.4) start as soon as phase 1 is done |
| 8 | The host has Java 25 and Podman 5.8, but no `jchaos/daemon/`, no `jchaos/bobshell/`, and the `jchaos` branch still carries the JDK tree | Phase 0 covers the checks, the branch reduction (needs operator approval), and the operator inputs |
| 9 | [`plan.md`](plan.md) section 4 calls `jchaos/` "untracked", but it is tracked | Acknowledge in WP0.2 |
| 10 | Several open items change code: release-branch CI run lookup, proxy reachability, triage worktree cost | Each is isolated behind an interface or a config value (see [13.9](#139-risks-and-pre-decided-fallbacks)) |

### 13.5.2 Orchestration model

```mermaid
flowchart TD
    Op["Operator (human)"] -->|"approvals, keys, repo settings, stage review"| Orch
    Orch["Orchestrator: Bob agent task<br/>(owns todo list, integration, gates)"]
    Orch -->|"spawn_subagent general (parallel WPs, own worktree)"| W1["Worker agent WP a"]
    Orch --> W2["Worker agent WP b"]
    Orch --> W3["Worker agent WP c"]
    Orch -->|"start_subtask (large serial WP, own todo list)"| S1["Serial task"]
    Orch -->|"spawn_subagent explore (read only)"| R["Conformance reviewer"]
    W1 & W2 & W3 & S1 -->|"handoff note"| Orch
    R -->|"findings"| Orch
```

* **Orchestrator.** One long-lived Bob task in Agent mode. It keeps the phase checklist with `update_todo_list`,
  creates worktrees, writes the WP briefs, merges, runs the full build, and decides when a phase gate is passed. It
  writes no feature code, except small integration fixes.
* **Workers.** `spawn_subagent` with type `general` for WPs that are bounded and parallel. Several `spawn_subagent`
  calls in one turn run in parallel. `start_subtask` is for a large serial WP that needs its own todo list (4.4, 5.3,
  6.1, 6.2), because only one subtask runs at a time. A failed worker is continued with its `resume_id`, not restarted.
* **Reviewers.** After each phase, one or more `explore` subagents (read only) compare the merged code with the
  sections of the architecture that the phase owns and report gaps. Reviewers never edit.
* **Parallelism limit.** At most **4** workers at once. Each parallel worker has its **own git worktree**, because two
  `mvnw verify` runs in one module collide on `target/`.

### 13.5.3 Workspace layout for parallel work

```
git worktree add --no-checkout -b wp/<id> ../jchaos-wt/<id> jchaos
git -C ../jchaos-wt/<id> sparse-checkout set jchaos     # skip the JDK tree
git -C ../jchaos-wt/<id> checkout
```

* `jchaos` is the **integration branch**. Workers commit on `wp/<id>`. The orchestrator merges with `--no-ff` in
  dependency order and runs `cd jchaos/daemon && ./mvnw verify` after each merge. A red build blocks the next merge.
* Every WP owns **disjoint paths** ([13.6](#136-implementation-phases-and-work-package-catalogue)). `jchaos/daemon/pom.xml` and
  `application.properties` belong to WP1.1 only. A worker that needs a dependency or a key writes a **change request**
  in its handoff, and the orchestrator applies it. To reduce this, WP1.1 declares every dependency of
  [13.2](#132-build) up front.
* Remove a worktree after its merge (`git worktree remove`).
* Commit messages end with the footer `Assisted-by: IBM Bob <version>` (project rule), one commit per logical step,
  with the WP id in the subject, for example `WP2.4: classify container failures`.

### 13.5.4 Work package brief template

The orchestrator pastes this into every `spawn_subagent` or `start_subtask` description. A brief is self-contained,
because the worker does not see the orchestrator's context unless `fork_context` is set (use it only when the WP
depends on earlier discussion).

```
WP <id>: <title>
Goal:        one paragraph, copied from 13.6
Read first:  the architecture sections listed for the WP (and nothing else unless needed)
Owned paths: files and packages the worker may create or edit
Read-only:   everything else (especially pom.xml, application.properties, other packages)
Consumes:    interfaces and tables that already exist (names and paths)
Provides:    interfaces, classes, files that other WPs will use
Tests:       table-driven tests derived from the listed doc tables, with the test class names
Done when:   acceptance bullets of 13.6, and "cd jchaos/daemon && ./mvnw verify" green in the worktree with no new warnings
Rules:       13.5.6 verbatim
Handoff:     the format of 13.5.7
```

### 13.5.5 Phase execution loop

1. Orchestrator: create worktrees, write briefs, spawn the parallel group.
2. Workers: implement test first for pure logic, then the code, then run `verify` in their worktree, commit, hand off.
3. Orchestrator: read handoffs, merge in dependency order, run `verify` on `jchaos`, resolve conflicts.
4. Reviewers (`explore`): conformance review against the phase's architecture sections and the checklist of
   [13.7](#137-phase-gates). Findings go back to the owning worker (`resume_id`) or to a new fix WP.
5. Orchestrator: confirm the gate, record deviations in the docs (with operator approval when the architecture changes),
   tick the phase in the todo list, and start the next phase.

### 13.5.6 Mandatory rules for every agent

1. **Docs are the contract.** Read the cited sections before coding. If a document is ambiguous, contradicts another
   one, or cannot be implemented as written, **stop that item**, finish the rest, and report it in the handoff. Do not
   guess and do not edit the architecture. The orchestrator asks the operator.
2. **Stay in your paths.** Never edit files you do not own. Never change an interface in the "Consumes" list. Ask for a
   change request instead.
3. **Package rules** ([13.1.1](#1311-java-package-layout)): talk to GitHub only through
   `GitHubGateway`, write SQLite only through `StateStore`, run `git` and `podman` only through `ProcessRunner`, and
   give every external call an explicit timeout. Inject `java.time.Clock` and never call `Instant.now()` directly, so
   that time rules can be tested.
4. **Intent first** (phases 3 and later). Any code that causes an external side effect (issue, comment, label, push,
   PR, review, merge, tag) first looks the object up by its marker or deterministic name, records an `intent` event,
   makes the call, and records `intent_done`. Each such operation has a test that crashes between the steps.
5. **Tests.** Every row of the tables the WP owns (trigger table, dispatch rules, failure classification,
   reconciliation cases, `events.type` catalogue, command schema) has a test. Unit and recovery tests use no network,
   no Podman, and no secret. A WP is not done without them.
6. **Security** (project `security.md`): latest stable dependency versions checked on Maven Central, no known critical
   or high CVE, no secret in code, logs, events, or test fixtures, no listener, TLS verification always on, and no
   exception text returned to untrusted parties (GitHub comments contain reason codes, not stack traces).
7. **Minimal change.** Implement what the WP lists. No extra features, no speculative abstractions.
8. **Report honestly.** State which tests ran and their result. Do not claim an acceptance bullet that was not run.

### 13.5.7 Work package handoff note

```
WP <id> handoff
Commit(s):         <sha list on wp/<id>>
Files:             created / changed
Provides:          public classes and methods other WPs may call (signatures)
Tests:             command run, counts, result
Deviations:        anything that differs from the docs, with the section number
Change requests:   pom.xml, application.properties, interface changes needed by someone else
Open questions:    ambiguities found (doc section, the two readings, a recommendation)
Follow-ups:        work noticed but not done
```

---

## 13.6 Implementation phases and work package catalogue

Sizes: **S** is one worker run, **M** needs a few iterations, **L** is run as a `start_subtask` with its own
todo list. "Read" lists the architecture sections the brief must cite. Paths are under `jchaos/daemon/src/main/java/jchaos/`
(tests under `src/test/java/jchaos/`) unless stated otherwise.

```mermaid
flowchart LR
    P0["Phase 0<br/>prepare"] --> P1["Phase 1<br/>skeleton and contracts"]
    P1 --> P2["Phase 2<br/>git and containers"]
    P1 --> P5a["5.1 schedule<br/>5.4 release.sh"]
    P2 --> P3["Phase 3<br/>stage mode"]
    P3 --> P4["Phase 4<br/>production pipeline"]
    P4 --> P5b["5.2 5.3 5.5<br/>release"]
    P5a --> P5b
    P4 --> P6["Phase 6<br/>recovery hardening"]
    P5b --> P6
    P2 -.-> P7["Phase 7 track<br/>real agent assets"]
    P3 --> P8a["8.1 stage smoke"]
    P7 --> P8a
    P6 --> P8b["8.2 to 8.5<br/>production acceptance"]
    P8a --> P8b
```

### Phase 0: Prepare (operator and orchestrator, no feature code)

| WP | Deliverable | Notes |
|----|-------------|-------|
| 0.1 | **Operator inputs checklist** ([13.10](#1310-operator-inputs-and-kickoff)) confirmed | Phases 1 to 6 need none of the secrets. Phase 7 needs the Bob Shell install and a Bob key. Phase 8 needs the GitHub token |
| 0.2 | **Reduce the `jchaos` branch** to `jchaos/` only (the operator does this, and it is no longer an open item in [`plan.md`](plan.md)) | Needs **operator approval** (it deletes the JDK tree from this branch, `master` keeps it). Not needed for phases 1 to 6 thanks to sparse worktrees, but it must be done before deployment |
| 0.3 | **Toolchain check**: Java 25, Maven, Podman rootless run (`podman run --rm --userns=keep-id` on a UBI image), `git` version, `.wt/`-style worktrees allowed for subagents | Also confirm that a subagent can edit files in a worktree (otherwise run all workers in the shared tree, one Maven run at a time) |
| 0.4 | **Orchestrator todo list** created from this catalogue | One item per WP, grouped by phase |

---

### Phase 1: Skeleton and contracts

**Phase 1 Acceptance criteria:** Daemon starts, refuses a second instance, fails the boot on a missing or invalid key, creates the schema (the DDL applies cleanly on SQLite), and logs no secret. `jchaosctl status` prints the mode and last heartbeat.

| WP | Deliverable | Owns | Read | Needs | Size |
|----|-------------|------|------|-------|------|
| 1.1 | Maven module `jchaos/daemon` with wrapper, `pom.xml` (Quarkus platform BOM, every dependency of 13.2, latest stable and scanned), `application.properties`, `JchaosConfig` (`@ConfigMapping`, every key of 10.1, validation, `Mode`), `Clock` bean, `Markers` class (issue, PR, and release markers, golden tests), JUnit/WireMock/Awaitility test setup, `mvnw verify` green | `pom.xml`, `application.properties`, `config/`, `Markers` | 10.1, 13.1, 13.2, 4.2, 5.4.2 | 0.3 | M |
| 1.2 | **Contract freeze**: Java interfaces and records, with no implementation. `GitHubGateway` (the **complete** operation list for phases 3 to 5, including a stage-mode refusal type), `ProcessRunner`, `MirrorManager`, `PodmanClient`, `StateStore` API, enums (`JobKind`, `JobState`, `CandidateStatus`), constants for `events.type` (14.5) and `sync_state` keys (14.2), `Intent` helper | package-info and interfaces in each package | 3.2, 13.1.1, 14, 3.4.5 | 1.1 | M |
| | **Design gate**: the operator reviews 1.2 (the one place where a wrong interface is expensive) | | | | |
| 1.3 | `StateStore`: single writer thread, read connections, Flyway `V1__schema.sql` copied from 14.1, CAS job transitions, `synchronous=FULL` for the listed transitions, DAOs for every table, persisted `not_before` | `store/`, `db/migration/` | 3.1, 3.4.5, 4.5, 14.1, 14.2 | 1.2 | L |
| 1.4 | `ProcessRunner` (no shell, timeouts, env-only secrets, output capture) and the **fake-executable test harness** (`git` and `podman` fakes on `PATH`) that later WPs reuse | `git/ProcessRunner`, `src/test/.../fakes/` | 3.1.1, 13.4 | 1.2 | S |
| 1.5 | `jchaos.result`: models and validators for `job.json` and `result.json` (schemas copied onto the classpath at build time, 2020-12), plus the extra checks of 14.3 | `result/` | 7.3, 14.3, the two `*.schema.json` | 1.2 | M |
| 1.6 | Startup lifecycle: instance lock, fail-fast config, `StartupEvent`/`ShutdownEvent` skeleton with the scheduler halted, JSON logging with the redaction filter, `jchaosctl status` and `doctor` skeleton (mode, heartbeat, DB integrity, `master` seed check as a pluggable check) | `ops/` (logging), `cli/`, lifecycle bean | 3.1, 3.3, 10.2, 12 | 1.2 | M |
| 5.1 | *(early start)* Release schedule parser and due rule: validation, due entry, latest-only, `missed` entries. Pure and clock driven | `release/Schedule*` | 5.4.1, 10.1 | 1.2 | S |
| 5.4 | *(early start)* `jchaos/scripts/release.sh` with `VERSION_MISMATCH` check, `RESULT:` first log line, and a test harness using fake `configure`, `make`, and `java` | `jchaos/scripts/release.sh`, its tests | 13.3.3, 5.4.1, 5.4.2 | none | S |

**Parallel group after 1.2:** 1.3, 1.4, 1.5, 1.6, 5.1, 5.4 (limit 4 at a time: start 1.3, 1.4, 1.5, 1.6 first).

---

### Phase 2: Git and containers

**Phase 2 Acceptance criteria:** With the stub `bob` image: success, `LIMIT_REACHED`, `BOB_UNAVAILABLE` (no attempt consumed, dispatcher paused 15 min), OOM, timeout, and invalid result are each classified as specified in [7.5](architecture/agent-containers.md#75-container-failure-modes-and-crash-recovery-policies). Worktrees are removed after a retry and kept `retention.failed-worktree` after a failure. Containers run on the internal network `network.name` and reach only the allowed hosts through the proxy (checked by `doctor` and at startup).

| WP | Deliverable | Owns | Read | Needs | Size |
|----|-------------|------|------|-------|------|
| 2.1 | `MirrorManager`: bare mirror, ref namespaces, mirror lock, `--no-tags` for upstream, worktree provisioning (`master` tip, PR branch, detached release branch), worktree deletion by recorded path without following symlinks (**never** `git worktree remove`) and retention, repair functions (stale locks, prune, fsck, re-clone) for the recovery pass, disk guard primitive. **All git invocations go through `GitCommand` (WP2.7)**. Tested against local bare repositories | `git/` (except `ProcessRunner`, `GitCommand`, `Intake*`) | 9, 9.1, 5.1.1, 3.4.3 step 1 | 1.4, 2.7 | M |
| 2.2 | `PodmanClient`: exact `podman run` argument assembly (golden tests of the argument list for every kind, the secret passed as `--env BOB_API_KEY`, `release` with no secret), inspect, kill, rm, list by label, network and proxy check used by `doctor`, with the `DoctorCheck` beans for Podman, the image and its `jchaos.bob-version` label, and the egress proxy and network, which `jchaosctl doctor` lists and the daemon runs at startup (a failure refuses the start, [10.2](architecture/configuration-and-operations.md#102-deployment)). Hardening of the `release` path: validate the `JOBS` value as `^[0-9]+$` before it reaches `release.sh`, and kill the parent process first (or the whole process group) on timeout so a child cannot outlive it, and ignore relative `PATH` entries when resolving executables | `podman/` | 7.2, 13.3.4 | 1.4 | M |
| 2.3 | **Stub agent image**: `Dockerfile.stub` (test only), stub `bob` that replays canned `bob.jsonl` and `result.json` per scenario, finished `agent-entrypoint.sh` (which also creates `/workspace/job/result.bundle` with `git bundle create <base_sha>..HEAD` for author and fix jobs), prompt templates `jchaos/docker/prompts/<kind>.md` | `jchaos/scripts/agent-entrypoint.sh`, `jchaos/docker/` | 13.3.1, 13.3.2, 7.1 | 0.3 | M |
| 2.4 | `BobOutcomeClassifier` and failure classification: the 7.5.1 table as a pure function of exit code, `OOMKilled`, `result.json` state, and the last events of `bob.jsonl`, with fixture files per case | `supervisor/classify/` | 7.5.1, 7.5.2, 5.3 rule 5 | 1.2, 1.5 | S |
| 2.5 | `ContainerSupervisor`: tick, `job.json` writer, launch, lease renewal, timeout kill, log and inspect capture, result harvest through the intake repository (`result.bundle` is fetched, verified and fetched into the mirror, a missing or invalid bundle is `INVALID_RESULT`), attempt accounting, `not_before` backoff, `bob.outage-pause`, teardown. Hardening of the untrusted `/workspace/job` files: result schema bounds (string lengths, array sizes), the `log` file-name pattern, a byte-based size check before reading, and opening files with `NOFOLLOW` | `supervisor/` | 7.5, 5.3, 9.1, 13.3.4, 3.4.5 | 1.3, 1.5, 2.1, 2.2, 2.4, 2.7 | L |
| 2.6 | E2E harness (Maven profile `e2e`, real rootless Podman, stub image) with the scenarios of phase 2: success, `LIMIT_REACHED`, `BOB_UNAVAILABLE`, OOM, timeout, invalid result, and a **hostile worktree** (the stub plants `core.fsmonitor`, a hook, `diff.external`, and a `commondir` redirection, and the daemon must execute none of them and still harvest or reject the job cleanly) | `src/e2e/` | 13.4, 13.5, 9.1 | 2.3, 2.5 | M |
| 2.7 | **Untrusted job repository** ([9.1](architecture/workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)): `GitCommand` hardened factory (`GIT_CONFIG_GLOBAL=/dev/null`, `GIT_CONFIG_NOSYSTEM=1`, `core.hooksPath=/dev/null`, `core.fsmonitor=false`, `protocol.allow=never` with per-command allowances, `--no-optional-locks`, `--no-ext-diff`, `--no-textconv`), with golden tests of arguments and environment. `IntakeRepository`: daemon-owned bare `intake/<job_id>.git` (alternates to the mirror, fsck on, no checkout), bundle fetch, tip equals `head_sha`, descends from `base_sha`, path and content checks with plumbing only, fetch into the mirror. Safe delete without following symlinks. `doctor` and startup check for git 2.45.1 or later. **Hostile-worktree tests against real git**: fsmonitor, a hook, `diff.external`, and `commondir` or `gitdir` redirection must not execute (skipped with a clear message when git is missing). Confirms the reference-clone fallback layout if worktrees cannot be made safe | `git/GitCommand`, `git/Intake*`, `ops/` (git check) | 9, 9.1, 8.2, 11, 7.2 | 1.4 | M |

**Parallel group:** 2.7 first (2.1 depends on `GitCommand`), then 2.1, 2.2, 2.3, 2.4, then 2.5, then 2.6.

---

### Phase 3: Stage mode

**Phase 3 Acceptance criteria:** End-to-end: a scan over a fixture upstream creates one candidate per commit, every commit gets a `triage` job, verdicts and `security` flags are published **by the daemon's own Publication Loop** (no test code calls `Publisher`), no write other than ledger writes reaches the (WireMock) GitHub, and `stage_blocked` is zero in a normal run.

| WP | Deliverable | Owns | Read | Needs | Size |
|----|-------------|------|------|-------|------|
| 3.1 | `GitHubGateway` core: REST client (timeouts, ETag, rate limits, `Retry-After`), reads, **ledger writes** (issues, comments, labels, label bootstrap), 5 second pacing, ref allowlist (with strict validation of `repo.slug`, the base branch, and branch prefixes, and `git check-ref-format` on every ref), **stage-mode refusal** with `stage_blocked` events, token passing to git through `GIT_CONFIG_*`. The operations that read the token scopes (`X-OAuth-Scopes`) and the server time (`Date`), with the `token scopes` and `clock skew` `DoctorCheck` beans, run by `doctor` and at startup ([10.2](architecture/configuration-and-operations.md#102-deployment)), and the clock gate of [3.4](architecture/daemon-design.md#34-crash-and-reboot-recovery). Log hardening: redact exception messages and MDC values, and add the base64 and URL-encoded forms of each token to the masked values. WireMock tests | `github/` | 3.2, 4.3, 4.4, 11, 3.5.4 | 1.2, 1.3 | L |
| 3.2 | `DailyScheduler` and ingest: fetch, enumerate (first-parent, `scan.since`, non-ancestor fallback), bug-id parse, candidate creation, T1 trigger input, catch-up after 24 h, `duplicate_bug_commit`. Tested against a fixture repository | `scan/` | 6, 5.1.1, 14.2 | 1.3, 2.1 | M |
| 3.3 | `Dispatcher` rules 1 to 6 as pure functions plus the loop, priority order, triage slot limit, pause (`PAUSE`, label, command), command-file consumer and all `jchaosctl` write commands except `release-verify` | `dispatch/`, `cli/` write commands, `ops/Commands*` | 5.3, 3.3, 14.4, 10.2 | 1.3, 2.5 | M |
| 3.4 | `LedgerWatcher`: watch cycle with watermark and ETags, T1 evaluation, revert of system label edits, control-issue pause, heartbeat, stage-only restrictions | `watch/` | 4.4, 5.2, 3.5, 4.3 | 1.3, 3.1 | M |
| 3.5 | Publication and reporting: **all text templates** with golden files (candidate issue, daily summary, control issue, report, `[jchaos] ALERT`), candidate-status to label mirror (candidate row first, label second), alert rules of section 12, daily report. Published text escapes or neutralizes `@mentions`, issue references, and `jchaos:v1` markers that come from upstream or agent content. Validate the `backupTo` path of command files (inside `$JCHAOS_HOME/backups/`, no symlinks) | `publish/`, `ops/` (alerts, report, backups) | 4.2, 4.3, 6, 12 | 1.1, 3.1 | M |
| 3.6 | Stage integration: in-process wiring test and e2e (fixture upstream, stub image, WireMock GitHub) proving the phase 3 acceptance criteria, **including that each of the three stage layers (watcher, dispatcher, gateway) refuses independently**. Publication is driven through the Publication Loop of WP3.7, not by direct calls to `Publisher`. **Test hardening (owner decision, 2026-12-03, also WP4.7):** `StageE2eTest` runs on the system clock, so a run that crosses 00:00 UTC splits the day's events; it takes a fixed clock for the daemon components, as the in-process stage tests already do | `src/e2e/stage/`, `src/test/.../stage/` | 13.5 phase 3, 3.5.4 | 3.1 to 3.5, 3.7 | M |
| 3.7 | **Daemon wiring of publication**: `PublicationLoop` (own `@Scheduled(every = "{jchaos.watch.interval}")` tick, skip while running): bootstrap of labels and the control issue, candidates by published signature (`published:<bug_id>`, SQLite row first, GitHub second), daily scan summary after each completed scan (`summarised_scan`), daily report of the previous UTC day (`last_report_date`, event counts bounded by an `until`), per-call failure isolation, and `github_unreachable` recording (`github_unreachable_since`). The same bootstrap is called by `DaemonLifecycle.start()` before the scheduler resumes (a failure logs a warning and does not refuse the start). An `AlertTick` (`@Scheduled(every = "5m")`) runs `AlertEngine.evaluateAll`, with the dedupe and force-push self-trigger fixes in `AlertEngine`. **Follow-up (owner decision, 2026-12-03):** a tick skipped because the previous pass is still running (`concurrentExecution = SKIP`) is logged at WARN (one line per skipped tick, with the pass duration), so a pass longer than `jchaos.watch.interval` is visible; test: a blocked pass and a second tick. (`AlertEngine.checkReleaseAlerts` now reads all release events, fixed 2026-12-03.) Tests: the loop against `RecordingGitHubGateway` (create, update, close, crash between GitHub and signature, outage, one failing candidate, summary once per scan, report once per day and after downtime), the lifecycle bootstrap, the alert tick | `publish/PublicationLoop`, `ops/AlertTick`, `ops/DaemonLifecycle`, `ops/AlertEngine`, `ops/DailyReportGenerator`, `store/` (`SyncKeys`, `countEvents` bound) | 4.4.1, 4.3, 6, 12, 3.3 | 3.1 to 3.5 | M |

**Parallel group:** 3.1, 3.2, 3.3 first (3.1 is on the critical path), then 3.4 and 3.5, then 3.7, then 3.6.

---

### Phase 4: Production pipeline

**Phase 4 Acceptance criteria:** End-to-end against WireMock: a candidate goes from `queued` to `merged` through author, review, gate, and squash merge with the specified message. Rejection, `REQUEST_CHANGES` with a fix, `CANNOT_BACKPORT`, exhausted attempts, and a failing CI gate each end in the specified terminal state. A `CANNOT_BACKPORT` with prerequisites blocks the candidate, backports the prerequisite first, and re-queues the author without consuming an attempt. A flaky CI failure ends in `CI_UNRELATED`, an empty retrigger commit, and a later merge, with at most `limits.max-ci-retriggers` retriggers. A CI run that never starts, times out, or is cancelled is retriggered the same way (T14) and ends in `failed` with `CI_UNAVAILABLE` when no retrigger is left. A cycle or a depth over `limits.max-prerequisite-depth` fails the candidate. Every terminal state closes the candidate's issue.

| WP | Deliverable | Owns | Read | Needs | Size |
|----|-------------|------|------|-------|------|
| 4.1 | Gateway **write operations**: push with allowlist, branch, PR, review, merge (with the daemon-built squash message), `update-branch`, empty retrigger commit, branch delete, Actions runs, jobs, and job logs. Idempotent lookup by marker or name, intent events, WireMock and local bare-repo tests | `github/` | 8.2, 8.3, 3.4.1, 3.4.4, 11 | 3.1 | L |
| 4.2 | Prerequisite graph: reporting, verification and `git log --grep` fallback, blocking, promotion, cascade, auto-discovery, depth, cycles, `prerequisite_epoch` | `watch/prereq/` | 5.3.1, 14.1 | 1.3, 2.1 | M |
| 4.3 | Triggers T2, T4, T5, T7, T8, T11, T12, T14 as pure functions, the candidate state machine of 8.1 (every edge a test), stage-to-production promotion of `staged` candidates | `watch/triggers/`, `watch/StateMachine` | 5.2, 8.1, 3.5.3 | 3.4, 4.2 | M |
| 4.4 | CI tracking and **Merge Gate**: `ci_runs`, run lookup by `head_sha` and `event=push`, G1 to G5, carry-over rules for sync commits, retrigger accounting (`CI_UNRELATED`, T14 timers `ci.start-timeout` and `ci.timeout`), failure-log capture | `gate/` | 8.3, 5.2, 14.1 | 4.1, 4.3 | L |
| 4.5 | Result processing: author `READY` (path checks run on the intake repository, no `.github/`, push from the mirror, open PR, labels; after a verified push it **may** delete `refs/jchaos/intake/<job_id>` with `IntakeRepository.deleteMirrorRef`, otherwise the supervisor sweep does after `retention.job-logs`), review posting, fix handling, `CANNOT_BACKPORT` paths, fix and stale ceilings, terminal outcomes and issue closing, the janitor, **which must be started by a loop** (a scheduled tick or a step of the watch cycle; today nothing calls it, owner decision 2026-12-03), with a test that the loop runs it | `pr/` | 8.2, 8.4, 7.3, 14.3 | 4.1, 4.3 | L |
| 4.6 | Merge train: one PR at a time, queue order (version-bump first, `cpu-security`, oldest), `update-branch`, conflict to `fix`, squash merge, `merge_commit`, prerequisite promotion after merge | `gate/train/` | 8.3 | 4.4, 4.5 | M |
| 4.7 | Production integration: the e2e scenarios of the phase 4 acceptance text (merged, `REQUEST_CHANGES`, `CANNOT_BACKPORT`, prerequisites, flaky CI, CI never started, cycle and depth), on a fixed clock like WP3.6 (owner decision, 2026-12-03) | `src/e2e/prod/` | 13.5 phase 4 | 4.1 to 4.6 | M |

**Parallel group:** 4.1 and 4.2 together, then 4.3, then 4.4 and 4.5 together, then 4.6, then 4.7.

---

### Phase 5: Release

**Phase 5 Acceptance criteria:** A due schedule entry produces one release branch at `base_sha`, and, only when the release job and the CI run both pass, one tag, a correct tag message (first 50 merged backports since the previous release, then "and N more"), and the report issue. A failing release job or CI run produces the branch, no tag, and a `[jchaos] Release Failure` issue. Several due entries produce one release and the rest are `missed`. A conflicting existing branch or tag raises an alert and creates nothing. The bump PR is opened `release.version-bump-days` before the date, is skipped when the tree already carries the version, and a missing bump yields `VERSION_MISMATCH`. `release-verify <tag> <branch>` after a human fix of `master` and an operator-created `release/<tag>-*` branch is accepted only when the preconditions of [14.4](architecture/data-formats.md#144-operator-command-files) hold, and then verifies and tags that branch. The version-bump PR is first on the merge train.

| WP | Deliverable | Owns | Read | Needs | Size |
|----|-------------|------|------|-------|------|
| 5.2 | Version bump: read and edit `make/autoconf/version-numbers`, T13, `release-prep/*` branch and PR, `release_bump:<tag>` state, `-2` fallback after a conflict, daemon diff check replacing G1, top train priority | `release/bump/` | 5.4.2, 8.3 | 4.1, 4.4, 5.1 | M |
| 5.3 | Release orchestration: T9, cut branch at `base_sha`, `release` job dispatch, parallel CI lookup by `head_sha` and `head_branch`, tag only on double success, tag message (first 50, then "and N more"), `[jchaos] Release` and `Release Failure` issues, `tag_conflict`, `release-verify` preconditions | `release/` | 5.4, 14.2, 14.4, 3.4.4 (release rows) | 2.5, 4.1, 4.4, 5.1, 5.2, 5.4 | L |
| 5.5 | Release e2e: the phase 5 acceptance text (single due, several due, failing job, failing CI, conflicting ref, missing bump, `release-verify`) | `src/e2e/release/` | 13.5 phase 5 | 5.3 | M |

---

### Phase 6: Recovery hardening

**Phase 6 Acceptance criteria:** The recovery tests pass, and killing the daemon at random points during an end-to-end run and restarting it ends with no duplicate GitHub object and the same final state as an uninterrupted run.

| WP | Deliverable | Owns | Read | Needs | Size |
|----|-------------|------|------|-------|------|
| 6.1 | Recovery pass steps 1 to 5 and 7, `boot_id` detection, SQLite integrity check and rebuild from markers, job lease rules, restoration of unpushed intake refs from `result.bundle` if the mirror was re-cloned, and the sweep of orphan intake refs (every `refs/jchaos/intake/*` whose job row is missing or whose job is not `SUCCEEDED` is deleted; needs a listing method on `IntakeRepository`, D8) | `recovery/` | 3.4.2, 3.4.3, 3.4.5 | phases 2 to 5 | L |
| 6.2 | GitHub reconciliation: **one test per row** of the 3.4.4 table, each seeded in SQLite and in WireMock (including pushing from re-fetched `result.bundle` after mirror re-clone, and requeuing if bundle missing/corrupt), stage-mode skipping of restricted rows | `recovery/reconcile/` | 3.4.4, 3.5.4 | 6.1 | L |
| 6.3 | Graceful shutdown with `INTERRUPTED` requeue, daily backups (7 kept), disk guard collection (finished worktrees, then job directories of `SUCCEEDED` and `FAILED` jobs regardless of `retention.*`, oldest first, then ccache; a job directory removed by the guard takes its intake ref with it, and the last step is `git gc --prune=30.days.ago` on the mirror under the mirror lock while no job is `RUNNING`), `jchaosctl gc` | `ops/`, `recovery/` | 3.3, 3.4.5, 9 | 6.1 | M |
| 6.4 | Kill-and-restart test: random-point `SIGKILL` during an e2e run, assert no duplicate GitHub object and the same final state as an uninterrupted run | `src/e2e/jchaos/` | 13.5 phase 6 | 6.1 to 6.3, 4.7, 5.5 | M |

---

### Phase 7: Real agent assets (parallel track after phase 2)

**Phase 7 Acceptance criteria:** The image builds from the UBI minimal base, runs as UID 1001 with a read-only root, and a manual run of each kind in the container produces a schema-valid `result.json`. Open items in [`plan.md`](plan.md) that concern the image are closed.

| WP | Deliverable | Needs |
|----|-------------|-------|
| 7.1 | `jchaos/docker/Dockerfile.agent` from a UBI minimal base on `registry.access.redhat.com`, non-root UID 1001, read-only root, Boot JDK 11, `jtreg`, `ccache`, Python, Git, Bob Shell from `jchaos/bobshell/`, clear failure when it is missing, version label and tag | `jchaos/bobshell/` |
| 7.2 | Egress proxy and systemd deployment: operator runbook, reference proxy configuration, reference systemd user unit `jchaos/systemd/jchaosd.service` (`SuccessExitStatus=143`, `RestartSec=10s`, `StartLimitIntervalSec=300s`, `StartLimitBurst=5`, `UMask=0077`), the answer to "how does an internal rootless network reach the proxy", and the `doctor` and startup checks verified against it. Closes the proxy items of [`plan.md`](plan.md) section 1 | 7.1, 2.2 |
| 7.3 | Capture real Bob signatures (invalid key, outage, `--max-turns`, `--max-cost`: the stream, the stderr and the exit code of each) and replace the fixtures of WP2.4, which follow the Bob Shell 2.1.0 source ([7.2.2](architecture/agent-containers.md#722-implementation-notes-and-deviations-wp23-stub-image-entrypoint-prompts)). Confirm `HTTPS_PROXY` handling (no connection around the proxy), the hosts that `bob run` needs with an API key (trim or confirm `proxy.allowed-hosts`), that a symlinked `~/.bob/skills` is followed, and the cost unit | Bob key, 7.1 |
| 7.4 | Skill validation: run each kind by hand in the image on prepared fixtures (varied recent `openjdk/jdk` commits) and fix the skills and prompts until each gives a schema-valid `result.json`. Skills are baked into the image ([7.1](architecture/agent-containers.md#71-image)), so each fix is an image rebuild with a new tag. Measure cold and warm ccache review, the `limits.pids` value, and the triage worktree cost | 7.1, 7.3 |

---

### Phase 8: Acceptance (operator-led, orchestrator assists)

**Phase 8 Acceptance criteria:** The stage procedure passes. Production acceptance is the success criterion of [section 1.1](architecture.md#11-purpose-goals-and-non-goals).

| WP | Deliverable |
|----|-------------|
| 8.1 | Stage smoke, the ten steps of [13.8](#138-stage-mode-acceptance-procedure). Findings update the architecture and [`plan.md`](plan.md) |
| 8.2 | Production prerequisites: repository settings ([10.2](architecture/configuration-and-operations.md#102-deployment)), the CI gate checks, the version-check format, the release-branch CI run, the CI retrigger ([`plan.md`](plan.md) sections 3 and 4). Each is a short experiment script with a recorded result |
| 8.3 | **Rehearsal on a scratch fork**: run production mode with `repo.slug` pointing at a throwaway fork (seeded `master`, Actions enabled) with the real Bob key, and a temporary near-term `release.schedule` entry, so that the first merge, the first release, and a kill-and-restart happen away from `jiekang/jchaos` |
| 8.4 | **Canary promotion** on `jiekang/jchaos` with `limits.max-containers=1` and `limits.max-open-prs=1`, until one backport PR is merged end to end. Then raise the limits step by step |
| 8.5 | Observe the first scheduled release (branch, CI, tag, report issue), then close the open items of [`plan.md`](plan.md) |

Phases 7 and 8 need a real Bob key, and phase 8 needs the repository settings of
[section 10.2](architecture/configuration-and-operations.md#102-deployment) and the repository content questions of
[`plan.md`](plan.md) resolved. Phases 1 to 6 do not.

---

## 13.7 Phase gates

A phase is done only when **all** of these hold, and the orchestrator records the result before starting the next phase.

| Gate | Check |
|------|-------|
| Build | `cd jchaos/daemon && ./mvnw verify` is green on `jchaos` with no new warnings. From phase 2, `-Pe2e` is also green |
| Acceptance | Every acceptance criterion of the phase in [13.6](#136-implementation-phases-and-work-package-catalogue) has a named test that passed. The handoff names it |
| Tables | Each table the phase owns has one test per row (triggers, dispatch rules, failure classes, reconciliation cases, command schema, event types) |
| Conformance review | An `explore` reviewer read the phase's architecture sections and the merged code, and its findings are fixed or accepted in writing |
| Security review | An `explore` reviewer checked: no secret in logs, events, fixtures, or command lines; ref allowlist and stage refusal covered by tests; dependency versions and scan result recorded (`jchaos/scripts/scan-deps.sh` ran and its result, tool version and database dates are recorded; the enforcer check pins versions; and unused dependencies such as the REST client are dropped until used); the daemon runs no git in an agent-writable directory; no listener |
| Docs | Deviations are folded into the architecture documents (with operator approval) or reverted. [`plan.md`](plan.md) lists only what is still open |
| Earlier phases | The tests of earlier phases still pass |

---

## 13.8 Stage-mode acceptance procedure

Run by the operator with a real `BOB_API_KEY` and a real `GITHUB_API_KEY` (fine-grained, scoped to
`jiekang/jchaos` only), `jchaos.mode=stage`, and a small `scan.since` (for example 3 days) so the first scan is small.

1. `jchaosctl doctor` passes: Podman, image, sizing, disk, token scopes, clock. The systemd user unit `jchaosd.service` is configured with `SuccessExitStatus=143`, `UMask=0077`, user lingering enabled (`loginctl enable-linger jchaos`), and starts cleanly (`systemctl --user status jchaosd`).
2. `jchaosctl scan-now`. The `[jchaos] Control` issue exists from startup. Within a minute of the scan (the
   Publication Loop's `watch.interval`) the `[jchaos] Daily scan` issue exists, one candidate issue
   exists per upstream commit in the window, and each has a `triage` job.
3. Wait for all triage jobs to end. Every candidate has a verdict (`ACCEPT` as `staged`, or `EXCLUDE` as `excluded`),
   a `security` flag, and a rationale in its issue. No candidate is stuck `queued` or `triaging` for longer than the
   `triage` timeout times `limits.max-attempts`.
4. Read at least 10 verdicts against the actual commits. Check that `ACCEPT` and `EXCLUDE` are plausible for JDK 11, and
   that obviously security-relevant commits are flagged. Record the cost and turns of the triage jobs
   (`bob.jsonl`) and adjust `bob.max-turns.triage` and `bob.max-cost.triage` if any job hit a limit.
5. Kill the daemon (`kill -9`) during a triage job and restart it. The recovery pass completes, the job is requeued or
   harvested, and there is no duplicate issue.
6. `jchaosctl pause`, then `resume`. No new triage job starts while paused, and the running one finishes.
7. Check the `events` table: `stage_blocked` is zero, and the GitHub audit shows no push, PR, ref, or tag created by the
   token.
8. Check the daily report issue comment (posted for the previous UTC day, on that day's `[jchaos] Daily scan` issue, by the first pass after 00:00 UTC) and that no log contains either key.
9. Check the open items of [`plan.md`](plan.md) that stage mode can settle (Bob error signatures, Bob caps, triage
    worktree cost, issue-creation rate limit) and update the architecture with the findings.

Promotion to production is allowed only after all steps pass and the production-only prerequisites of
[section 10.2](architecture/configuration-and-operations.md#102-deployment) are done (repository settings, content of
`master`, CI gate checks from [`plan.md`](plan.md)).

---

## 13.9 Risks and pre-decided fallbacks

| Risk | Where | Fallback decided now |
|------|-------|----------------------|
| `--userns=keep-id` or the read-only mirror mount does not work for worktrees | 2.1, 2.2, 2.7, 7.4 | Keep worktree provisioning behind `MirrorManager` so that **reference clones** ([9](architecture/workspaces-and-git.md)) replace worktrees without changing callers. The trust rules of [9.1](architecture/workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent) apply to either layout |
| Real Bob error output differs from the fixtures | 2.4, 7.3 | Only `BobOutcomeClassifier` and its fixtures change. An unknown final event is classified as a workload failure, so it consumes an attempt and never loops silently |
| GitHub starts no run for a release branch created at a known commit | 5.3, 8.2 | Per [`plan.md`](plan.md) section 3: the empty-commit fallback needs an architecture exception, so keep the CI lookup behind a `ReleaseCiLocator` and stop at the experiment result rather than guess |
| Strict CI is too flaky or too costly | 4.4, 8.2, 8.3 | Restrict `JDK_SUBMIT_PLATFORMS` (configuration only) as already described in [`plan.md`](plan.md) |
| First scan creates hundreds of issues, and GitHub throttles | 3.1, 8.1 | Pacing is already 5 seconds. Add backoff on secondary limits in 3.1 and measure in 8.1 |
| Triage worktrees (about 700 MB each) are too slow or large | 2.1, 7.4 | Provision worktrees through one method so that a sparse or shared checkout can be added later. Do not build it before it is measured |
| Parallel agents conflict on shared files | all | Disjoint ownership, a worktree each, change requests for `pom.xml`, and the orchestrator as the only merger |
| An agent silently changes the architecture | all | Rule 1 of [13.5.6](#1356-mandatory-rules-for-every-agent), and the conformance reviewer in each gate |
| Context exhaustion on large WPs (3.1, 4.1, 4.4, 4.5, 5.3, 6.1, 6.2) | L-size WPs | Run them as `start_subtask` with a todo list, cite only the listed sections, and split by trigger or by table rows if a worker reports it cannot finish |

---

## 13.10 Operator inputs and kickoff

| Input | Needed by | Notes |
|-------|-----------|-------|
| Approval to reduce the `jchaos` branch (WP0.2) | before deployment | Destructive for the branch, not for `master` |
| Design-gate review of the contracts (after WP1.2) | phase 2 | The only mandatory review before phase 8 |
| Bob Shell install in `jchaos/bobshell/` and an Inference-scope `BOB_API_KEY` | phase 7 | Untracked, never committed |
| `registry.access.redhat.com` is used by default (no login required) | WP7.1 | Use `BASE_IMAGE=registry.redhat.io/...` and `podman login registry.redhat.io` only if switching to the authenticated registry |
| Fine-grained `GITHUB_API_KEY` limited to the target repository (Contents, Pull requests, Issues read/write, Actions read-only) | phase 8 | A second token for the scratch fork in WP8.3 |
| Scratch fork with `master` seeded and Actions enabled | WP8.3 | |
| Repository rulesets and branch protection | WP8.2 | [10.2](architecture/configuration-and-operations.md#102-deployment) |

**Kickoff prompt for the orchestrator task** (Agent mode):

> Read `jchaos/docs/implementation.md` and `jchaos/docs/architecture.md`. Create the todo list from section 13.6.
> Execute phase 0, then phase 1 following sections 13.5 to 13.7: create one worktree per parallel WP, spawn workers
> with the brief template, merge in dependency order, run `verify`, run the conformance and security reviewers, and stop
> at the design gate after WP1.2 and at the end of every phase to report the gate result. Do not edit the architecture
> documents without asking me.
