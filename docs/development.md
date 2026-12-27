[← Architecture overview](architecture.md)

# jchaos development guide

How the jchaos system is laid out and built, for people who change it: the repository layout, the Java packages, the
build, the tests, and the rules every change follows. The [architecture documents](architecture.md) remain the contract;
anything not decided here is decided there. This file does not describe how to operate the system (see the
[runbook](runbook.md)).

---

## 1. Repository layout (`jchaos` branch)

```
jchaos/
  docs/                          these documents (architecture.md, architecture/, runbook.md, development.md)
  skills/                        agent skills (jchaos-job-contract, triage-patch, backport-author,
                                 backport-reviewer, ci-failure-assessor) and the job and result JSON schemas
  scripts/
    agent-entrypoint.sh          container entrypoint for the agent kinds
    release.sh                   container entrypoint for release (no Bob, no secret)
    build-agent-image.sh         builds jchaos-agent:<version> from the operator inputs
    scan-deps.sh                 Trivy scan of the packaged jar (section 3.5)
  docker/
    Dockerfile.agent             jchaos-agent image
    Dockerfile.stub              test-only image with a stub bob (docker/stub/bob), used by the e2e tests
    prompts/<kind>.md            fixed prompt templates
  proxy/                         egress proxy (Containerfile, jchaos_proxy.py and its unit tests, allowed-hosts.txt)
  systemd/                       jchaosd.service, jchaos-proxy.service
  bobshell/                      local Bob Shell install copied into the image (untracked, in .gitignore, never committed)
  daemon/                        the single Maven module (jchaosd + jchaosctl)
    pom.xml
    src/main/java/jchaos/...
    src/main/resources/{application.properties,db/migration/V*.sql}
    src/test/java/jchaos/...
    src/test/resources/{bob-fixtures,golden}
    src/e2e/java/...             opt-in end-to-end tests (profile e2e)
```

`jchaos/daemon/` is one Maven module with groupId `io.github.jiekang.jchaos`, artifactId `jchaos-daemon`, and Java
package root `jchaos`. It builds **one** Quarkus `fast-jar`. The daemon starts from `quarkus-run.jar`, and `jchaosctl`
is the same jar run with a subcommand (Picocli command mode, one `@TopCommand`, `jchaos.cli.JchaosCommand`); the
`jchaos` command with no subcommand is the daemon. The `jchaos` branch has no `.github/workflows`
([section 2.1](architecture.md#21-branch-model)).

### 1.1 Java packages

| Package | Contents | Architecture reference |
|---------|----------|------------------------|
| `jchaos.config` | `JchaosConfig` (`@ConfigMapping(prefix = "jchaos")`) and `JchaosConfigValidator`, `Mode`, `ReleaseScheduleEntry`, `Secrets` and `EnvSecrets` (the two credentials, from the environment only), `PrivateFiles` (0700/0600 helpers) | [10.1](architecture/configuration-and-operations.md#101-jchaosproperties-defaults) |
| `jchaos.model` | Shared enums (`CandidateStatus`, `JobKind`, `JobState`, `TriageVerdict`) and `Ulid`, used by `store`, `github`, and the packages above them | [4.2.1](architecture/state-model.md#421-candidate-status), [4.5](architecture/state-model.md#45-sqlite-schema-logical) |
| `jchaos.store` | `StateStore` (single writer thread) with `SqliteStateStore`, `ReadOnlyState` (the read-only opener of `jchaosctl`), records and patches for `candidates`, `candidate_prerequisites`, `jobs`, `ci_runs`, `events`, `daily_stats`, `sync_state`, `EventTypes`, `SyncKeys`, `Intent`; Flyway migrations `db/migration/V*.sql` (`V1__schema.sql` is the DDL of [14.1](architecture/data-formats.md#141-sqlite-schema-migration-v1__schemasql)) | [4.5](architecture/state-model.md#45-sqlite-schema-logical), [14](architecture/data-formats.md) |
| `jchaos.scan` | `DailyScheduler` (upstream ingest from `openjdk/jdk`, candidate creation) and `ScanRetryScheduler` (retry of a failed scan, catch-up of a missed one) | [6](architecture/daily-scan.md) |
| `jchaos.watch` | `LedgerWatcher`, `StateMachine` (status transitions), the trigger classes under `triggers/` (pure functions of state; T9 and T13 also of the release schedule and the clock), the prerequisite graph under `prereq/` (blocking, promotion, cascade, depth and cycle checks, [5.3.1](architecture/jobs-and-scheduling.md#531-prerequisite-sequencing-and-cascading-failures)), and the watch cycle's part of the CI assessment evidence | [4.4](architecture/state-model.md#44-watch-cycle-every-60-s), [5](architecture/jobs-and-scheduling.md), [8.3.1](architecture/pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver) |
| `jchaos.publish` | `Publisher`, `LabelMirror`, `Templates` (all published text), `TextSanitizer`, and the `PublicationLoop` that calls them: candidate issues, labels, the daily scan summary, the daily report ([4.4.1](architecture/state-model.md#441-publication-pass)) | [4.2](architecture/state-model.md#42-one-issue-per-candidate), [4.3](architecture/state-model.md#43-label-vocabulary), [6](architecture/daily-scan.md) |
| `jchaos.dispatch` | `Dispatcher`, `DispatchRules`, `LaunchPlanner` and `ProductionLaunchPlanner` (the `job.json`, workspace start point and feedback files of each job kind); open-PR ceiling, triage slot limit, pause | [5.3](architecture/jobs-and-scheduling.md#53-dispatch-rules) |
| `jchaos.supervisor` | `ContainerSupervisor`, failure classification (`classify/`, `BobOutcomeClassifier`), attempt accounting, `result.json` validation, `bob.jsonl` inspection, `UntrustedFiles`, `CiEvidenceSweep` | [7.5](architecture/agent-containers.md#75-container-failure-modes-and-crash-recovery-policies) |
| `jchaos.gate` | `MergeGate` (strict G1 to G5, no baseline), `CiTracker`, `CiRerun` (`CI_UNRELATED` retrigger), the merge train (`train/MergeTrain`) | [8.3](architecture/pull-request-lifecycle.md#83-review-and-the-merge-gate) |
| `jchaos.pr` | `ResultProcessor` (outcomes of author, review, and fix jobs: PR creation, push verification, review posting, terminal issue closure) and `Janitor` (stuck or abandoned open PRs) | [8.2](architecture/pull-request-lifecycle.md#82-opening-a-pr), [8.4](architecture/pull-request-lifecycle.md#84-terminal-outcomes) |
| `jchaos.github` | `GitHubGateway` and `DefaultGitHubGateway` (REST client, pacing, stage-mode refusal), `RefAllowlist`, `Markers`, `Labels`, snapshots and result DTOs | [3.2](architecture/daemon-design.md#32-components), [11](architecture/security-model.md#11-security-model) |
| `jchaos.git` | `ProcessRunner` (`DefaultProcessRunner`), `GitCommand` (hardened git factory), `MirrorManager` (`GitMirrorManager`, `MirrorLock`), worktree provisioning, `IntakeRepository`, `SafeDelete` | [9](architecture/workspaces-and-git.md) |
| `jchaos.podman` | `PodmanClient` (`CliPodmanClient`), `ContainerSpec`: launch arguments, inspect, kill, rm, egress check (through `ProcessRunner`) | [7.2](architecture/agent-containers.md#72-container-contract) |
| `jchaos.release` | Release orchestration: `Schedule` (`release.schedule` parsing and due-date rule), `ReleaseOrchestrator` (version-bump PR, branch, `release` job, tag, tag message, `[jchaos] Release` issue), `bump/` (`VersionBumpService`) | [5.4](architecture/jobs-and-scheduling.md#54-release-and-tagging) |
| `jchaos.result` | `JobInput` and `JobResult` models, `JobContract` (validation against the schema files `jchaos/skills/jchaos-job-contract/job.schema.json` and `result.schema.json`, copied onto the classpath at build time), and `ResultChecker` (the checks the schemas cannot express, [14.3](architecture/data-formats.md#143-agent-job-input-and-result)) | [7.3](architecture/agent-containers.md#73-resultjson-contract) |
| `jchaos.recovery` | `RecoveryPass` (startup recovery and reboot detection), `DatabaseRecovery`, `reconcile/GitHubReconciler` | [3.4](architecture/daemon-design.md#34-crash-and-reboot-recovery) |
| `jchaos.ops` | `DaemonLifecycle`, `InstanceLock`, `BootId`, command files (`CommandFiles`, `CommandConsumer`, `PAUSE` handling), `DiskGuard`, `AlertEngine` and `AlertTick`, `DailyReportGenerator`, the log redaction filter (`RedactingLogFilter`, `SecretRedactor`), `LogRetention`, `PermissionsCheck`, `BackupService`, and the `DoctorCheck` implementations | [12](architecture/observability.md#12-observability) |
| `jchaos.cli` | `jchaosctl` commands (Picocli): `status`, `jobs`, `pause`, `resume`, `scan-now`, `cancel`, `release-verify`, `gc`, `doctor`. Command files follow [14.4](architecture/data-formats.md#144-operator-command-files) | [10.2](architecture/configuration-and-operations.md#102-deployment) |

Rules that apply to all packages: components talk to GitHub only through `GitHubGateway`; they write to SQLite only
through `StateStore`; they run `git` and `podman` only through `ProcessRunner`; every external call has an explicit
timeout; and they take time from an injected `java.time.Clock`, never from `Instant.now()`.

---

## 2. Rules for changing the code

1. **The architecture is the contract.** Read the cited sections before changing code. If a document is ambiguous,
   contradicts another one, or cannot be implemented as written, stop and ask the owner; do not guess, and change an
   architecture document only with the owner's approval.
2. **Package rules** ([section 1.1](#11-java-packages)): GitHub only through `GitHubGateway`, SQLite writes only through
   `StateStore`, `git` and `podman` only through `ProcessRunner`, explicit timeouts, an injected `Clock`.
3. **Ref allowlist.** Every ref the daemon pushes or deletes on GitHub passes `RefAllowlist` (strict: no force-push, no
   direct push to the base branch or to `jchaos`, no moving or deleting of tags;
   [security model](architecture/security-model.md#11-security-model)). A new kind of ref is added to the document
   first, then to the allowlist.
4. **Intent first.** Any code that causes an external side effect (issue, comment, label, push, PR, review, merge, tag)
   first looks the object up by its marker or deterministic name, records an `intent` event, makes the call, and records
   `intent_done`. Each such operation has a test that crashes between the steps.
5. **No git in agent-writable directories.** The daemon never runs `git`, or any other program, with its working
   directory inside a directory the agent can write ([9.1](architecture/workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)).
   A plain `git` there would execute a `core.fsmonitor` or hook that the agent planted; `GitCommand` neutralizes
   these settings, so use it.
6. **Document before you add.** A new `events.type` or `sync_state` key is added to
   [`data-formats.md`](architecture/data-formats.md) first (with the owner's approval), then to `EventTypes` or
   `SyncKeys`; `EventCatalogueTest` compares the code with the document.
7. **Security.** No secret in code, logs, events, command files, or test fixtures (the redaction filter is a backstop,
   not a licence); no listener; TLS verification always on; no exception text sent to untrusted parties (GitHub
   comments contain reason codes, not stack traces).
8. **Tests for every table row.** Every row of the tables the code implements (trigger table, dispatch rules,
   failure classification, reconciliation cases, `events.type` catalogue, command schema) has a test. Unit and
   recovery tests use no network, no Podman, and no secret.

---

## 3. Build

### 3.1 Tooling and dependencies

* **Tooling.** Maven with the Maven Wrapper checked in under `jchaos/daemon/` (`distributionSha256Sum` set). Java 25
  (LTS) is the language level (`maven.compiler.release=25`).
* **Versions live in `pom.xml` and nowhere else in the docs.** Quarkus is pinned through the Quarkus platform BOM in
  `dependencyManagement`. Policy for every dependency and plugin: the latest stable release, actively maintained, and
  checked for known vulnerabilities before the pin and after every change (section 3.5). Versions are not repeated in
  documentation.
* **Quarkus extensions** ([3.1.1](architecture/daemon-design.md#311-quarkus-building-blocks)): `quarkus-arc`,
  `quarkus-scheduler`, `quarkus-picocli`, `quarkus-logging-json`. `quarkus-config-yaml` is not used (properties only).
  Jackson (`jackson-databind`) serves the daemon's JSON and the JDK `HttpClient` serves GitHub access.
* **Other dependencies:** `org.xerial:sqlite-jdbc`, `org.flywaydb:flyway-core`, and a JSON Schema validator
  (`com.networknt:json-schema-validator`, draft 2020-12). Test scope: JUnit 5 (`quarkus-junit`), AssertJ, WireMock,
  Awaitility.

### 3.2 Fixed settings

`src/main/resources/application.properties` holds only fixed settings, not operator settings: `fast-jar` packaging,
`quarkus.scheduler.start-mode=halted` (the recovery pass resumes the scheduler), virtual threads, JSON logging with the
redaction filter (console to stderr, so that stdout carries only the output of a `jchaosctl` command), and a rotated
JSON log file in the `prod` profile. No HTTP extension is on the classpath, so the daemon has no listener; a boot test
(`ApplicationBootTest`) asserts that the HTTP configuration class is absent. `quarkus.http.host-enabled` is
deliberately not set, because it would only be an unrecognized key. `jchaos.*` operator settings are not set there,
except for the non-secret `jchaos.home` and test and dev defaults. Their defaults live in `JchaosConfig` and match
[section 10.1](architecture/configuration-and-operations.md#101-jchaosproperties-defaults).

### 3.3 Commands

Run them from `jchaos/daemon/`, where the wrapper lives.

```
cd jchaos/daemon && ./mvnw -B -ntp verify           # build, unit and recovery tests
cd jchaos/daemon && ./mvnw -B -ntp verify -Pe2e     # also the end-to-end tests (rootless Podman)
```

* Output: `jchaos/daemon/target/quarkus-app/` (the fast-jar), copied by the operator to `$JCHAOS_HOME/app/`.
* Agent image: place the operator inputs in `jchaos/docker/` and `jchaos/bobshell/`, then run
  `jchaos/scripts/build-agent-image.sh` (it checks the inputs, reads the Bob version, and builds `jchaos-agent:<version>`,
  [section 7.1](architecture/agent-containers.md#71-image)).
* The JSON console logs flood the terminal. Redirect the build to a file and filter it, for example
  `./mvnw -B -ntp verify > /tmp/build.log 2>&1; grep -E "Tests run:|BUILD|ERROR" /tmp/build.log | grep -v '^{'`.
* The compiler runs with `-Xlint:all,-classfile -Werror`: a new warning fails the build. The `jansi` and `Unsafe` WARN
  lines of the Maven JVM, the Quarkus `argLine` note, and the "no defined module name" WARN do not come from the project.
* Tests run in UTC (`-Duser.timezone=UTC` in the surefire `argLine`): the daemon refuses to start in any other JVM time
  zone, and so does a production run (`java -Duser.timezone=UTC -jar quarkus-run.jar`).
* Tests that read the documents (`EventCatalogueTest`) and the e2e tests that build the stub image use paths relative to
  the module, so run them with the working directory `jchaos/daemon/`.

### 3.4 Build checks

The enforcer plugin runs `dependencyConvergence`: a dependency that resolves to two versions fails the build. The pinned
BOM plus explicit versions plus that rule are the equivalent of a lockfile. `./mvnw dependency:tree` is part of the
checklist when a dependency changes. The JSON Schema files are copied from `jchaos/skills/jchaos-job-contract/` onto the
classpath in `process-resources`, so the daemon and the agent skills validate against the same files.

### 3.5 Dependency scan

The vulnerability scan is a gate step, not part of the build (the build stays offline). After `verify`, run
`jchaos/scripts/scan-deps.sh` (Trivy over `target/quarkus-app`; it exits 1 on a HIGH or CRITICAL finding;
`TRIVY_OFFLINE=1` reuses the databases in `~/.cache/trivy`). Scan the agent and proxy images with `trivy image` before
deployment. Trivy is the accepted equivalent of the Mend scan that the security rules name. Handling: CRITICAL fixed or
mitigated within 24 hours, HIGH within 30 days, MEDIUM at the next release cycle (90 days), each recorded with a due
date.

---

## 4. Test strategy

| Level | Scope | Tools | When it runs |
|-------|-------|-------|--------------|
| Unit | Pure decision logic (triggers, dispatch rules, failure classification, release schedule and due rules, version-bump edit, prerequisite graph (blocking, promotion, cascade, `limits.max-prerequisite-depth`, cycles, commit verification and `git log --grep` fallback), `CI_UNRELATED` retrigger limit, `duplicate_bug_commit` handling, label and status mapping), `StateStore` against a temporary SQLite file, `result.json` and `job.json` validation against the schemas (including the cases of [14.3](architecture/data-formats.md#143-agent-job-input-and-result)), command-file handling, `GitHubGateway` against WireMock (ref allowlist, stage-mode refusal, pacing, conditional requests, rate limits), `ProcessRunner` against fake `git` and `podman` scripts, published text against golden files, the agent assets (entrypoint, prompts, skills, stub `bob`), `jchaosctl` through `@QuarkusMainTest` | JUnit 5, WireMock, fake executables on `PATH` | Every build (`verify`) |
| Recovery | Kill-and-restart scenarios: each reconciliation case of [section 3.4.4](architecture/daemon-design.md#344-github-reconciliation-cases), `boot_id` mismatch, crash between each pair of steps of the push, PR, and merge sequences | Same fakes, state seeded in SQLite, daemon beans started in-process | Every build |
| End-to-end | A real daemon process, a real rootless Podman, a local bare git repository standing in for upstream and for the target repo's remote, WireMock standing in for the GitHub API, and a **stub `bob`** installed in a test image (`jchaos-agent:stub`, built from `docker/Dockerfile.stub`) that writes canned `bob.jsonl` and `result.json` per scenario (success, `LIMIT_REACHED`, auth error, outage, schema-invalid result, OOM, timeout) | Maven profile `e2e` (sources in `src/e2e/java`), requires Podman | On demand and before a release of the daemon |
| Manual stage smoke | A real Bob key and the real repository in stage mode, as described in the runbook section [Stage-mode acceptance](runbook.md#stage-mode-acceptance) | Operator | Before the first promotion, and after any change to skills or prompts |

Unit and recovery tests must pass with no network, no Podman, and no secret. There is no automated test against the real
GitHub API or the real Bob service. The proxy has its own unit tests (`cd jchaos/proxy && python3 -m unittest -v`; loopback
only).

**GitHub App mode (`jchaos.github.auth=app`) needs no real App in tests.** The test helper `AppKeys` (package
`jchaos.github`) generates RSA keys with `KeyPairGenerator` and writes them as PKCS#8 or PKCS#1 PEM files with mode 0600
(`AppKeys.write`), and the App tests (`AppCredentialsTest`, `GitHubBeansTest`, `AppPrivateKeyTest`, `JwtSignerTest`)
mint installation tokens against WireMock with a fixed `Clock` and verify each JWT with the matching public key. A test
that needs an App builds a key pair, writes the PEM into a `@TempDir`, and passes the client ID and the file path
through `EnvSecrets` (`GITHUB_APP_CLIENT_ID`, `GITHUB_APP_PRIVATE_KEY_FILE`) and `jchaos.github.auth=app` through
`TestConfig.of(dir, Map.of("jchaos.github.auth", "app"))`. The identity tests (`GitIdentityTest`, `GitIdentityProviderTest`) cover the `<slug>[bot]` commit identity
the same way. For a throwaway key outside the tests: `openssl genrsa -traditional -out /tmp/app.pem 2048 && chmod 0600
/tmp/app.pem` (the PKCS#1 form that GitHub downloads).

Test code lives in `src/test/java/jchaos/`, in the packages of the code it tests, plus `agent` (agent assets and the
stub `bob`), `prod` and `stage` (whole pipelines driven in-process), and `fakes` (`FakeExecutables`, `GitFixture`,
`MutableClock`, `RecordingGitHubGateway`, `RecordingPodman`, `TestConfig`, `WireMockGitHub`). Fixtures are in
`src/test/resources/bob-fixtures` (recorded `bob.jsonl` outcomes) and `src/test/resources/golden` (published text).

---

## 5. Gotchas

* A plain `SmallRyeConfigBuilder` in a unit test needs `.withConverter(Duration.class, 100, new io.quarkus.runtime.configuration.DurationConverter())`.
* The production jar needs `JCHAOS_HOME` (with a `jchaos.properties` that sets `jchaos.image.tag`), both secrets for the
  daemon (`GITHUB_API_KEY` and `BOB_API_KEY`, or in App mode `GITHUB_APP_CLIENT_ID`, an owner-only
  `GITHUB_APP_PRIVATE_KEY_FILE` and `BOB_API_KEY`, with `jchaos.github.auth=app`), and `-Duser.timezone=UTC`. To try it,
  use a throwaway home; `status` and `doctor` need no keys.
* `quarkus-picocli` needs exactly one `@TopCommand`; `@QuarkusMainTest` runs the real entry point.
* A `${JCHAOS_HOME}` in a `%prod` property that is read while packaging fails `verify` (`SRCFG00011`): give it a default,
  as the log file path does.
* A `LoggingFilter` must format the record first, then call `setMessage(text, FormatStyle.NO_FORMAT)`;
  `getFormattedMessage()` is deprecated.
* `-Xlint:try` fails on an unused try-with-resources variable. AssertJ `assertThat(store.write(...))` is ambiguous: use a
  typed helper.
* `ResultSet.wasNull()` must be called right after the column read.
* `json-schema-validator` needs an absolute IRI as the schema `$id`; the schemas name themselves `jchaos.job.v1`, so
  `JobContract` rewrites the `$id` in memory.
* `ProcessBuilder` resolves a bare command with the parent's `PATH`; `DefaultProcessRunner` resolves it in the child's, so
  that a spec or a test harness can pin the tools it runs.
* An existing `jchaos-agent:stub` image can be stale. Rebuild it from `jchaos/` with
  `podman build -q -f docker/Dockerfile.stub -t jchaos-agent:stub .`.
