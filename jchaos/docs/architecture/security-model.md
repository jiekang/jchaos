[← Architecture overview](../architecture.md)

# 11. Security Model

* **Credential separation**: the GitHub credential exists only in the daemon process. In PAT mode it is `GITHUB_API_KEY`.
  In App mode it is the GitHub App private key file (`GITHUB_APP_PRIVATE_KEY_FILE`) and the installation token minted
  from it. Either one is passed to git through `GIT_CONFIG_*` environment variables, never on a command line or in a
  remote URL. Agent containers receive only `BOB_API_KEY`, and the `release` container receives no secret. The
  `GITHUB_APP_*` names are reserved, so no container can be given them, and the key file is never mounted into a
  container. A compromised or misbehaving agent therefore cannot push, merge, or modify issues.
* **Identity**: `jchaos.github.auth` selects who the daemon is on GitHub. With `pat` (the default) it acts as the
  repository owner (`jiekang`) with a fine-grained personal access token. This is a deliberate demo simplification. It
  means GitHub-side rulesets cannot restrict the daemon from the owner, so they are a backstop and the Gateway's ref
  allowlist (below) is the control that matters. The token has no use outside `jiekang/jchaos` and its scopes are the
  least privilege listed in the next item. With `app` it acts as a GitHub App installed on `jiekang/jchaos`, whose
  login is `<slug>[bot]`. That identity is not the owner, so the rulesets apply to it unless the App is a bypass actor
  (see "Ruleset bypass" below). The App identity is also the commit identity of agents and of the daemon
  ([section 9](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)).
* **Least privilege token**: in PAT mode use a fine-grained token limited to `jiekang/jchaos` with Contents, Pull requests,
  Issues, and Actions read/write. Actions read is needed for workflow runs, jobs, and job logs (the Merge Gate and the
  release verification). Actions write is needed for one call only, `POST /actions/runs/{run_id}/rerun-failed-jobs`,
  which runs the failed jobs of a CI run again instead of the whole run ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)).
  The token must not have the classic `workflow` scope (which would let it change workflow files) or admin scopes. A
  classic token needs `repo` and no other scope for the re-run. `doctor` cannot read the permissions of a fine-grained
  token. GitHub reports a missing Actions write permission as `403`, which the Gateway treats as "cannot re-run": a PR
  then falls back to the empty retrigger commit, and a release is not re-run.
* **Least privilege App permissions**: in App mode the same least privilege is expressed as the App's repository
  permissions: Contents, Pull requests, Issues and Actions read/write, and Metadata read, and nothing else (no
  `Workflows`, no `Administration`, no organisation or account permissions, no webhooks). Unlike a fine-grained PAT,
  these are readable: the `github app` check of `doctor` (and of the daemon at startup) reads them with
  `GET /repos/{slug}/installation`, requires the installation to be on selected repositories (`repo.slug` only), and
  fails on a missing permission and on any prohibited extra one.
* **Repository-scoped installation token**: the App private key is used only to sign a short-lived JWT (at most 10
  minutes), which the daemon exchanges for an **installation token**. The token lives for 1 hour, is requested for the
  one repository (`repo.slug`) and for the permissions above, is kept in memory, refreshed 5 minutes before it expires,
  and is used for both the REST API and `git fetch` and `git push`. It is never written to disk, a log, or a
  container, and `SecretRedactor` also matches the `ghs_` token shape, JWTs and PEM key blocks.
* **The private key file is a crown jewel**: in App mode the key file (`~/.config/jchaos/github-app.pem`, mode 0600,
  checked by `doctor` and at startup) replaces the PAT as the most valuable secret on the host. Anyone who holds it can
  mint installation tokens for the one repository, with the App's permissions, until the key is deleted in the App
  settings. It cannot reach other repositories, change workflow files, or administer the repository. It is read once at
  start (rotation is a file replacement plus a restart), and a leaked key is revoked by deleting it on GitHub.
* **Ref allowlist**: fine-grained tokens cannot be limited to branches, so the Gateway enforces it in code. It pushes only
  `refs/heads/backport/*`, `refs/heads/release-prep/*`, new `refs/heads/release/*` branches, and new `refs/tags/*` release
  tags, and it changes `master` only by merging a pull request through the API. It never pushes to `jchaos` (which holds
  the daemon's own code and skills), never force-pushes, never updates or deletes an existing release branch (a replacement
  release branch after a failed verification is created by the operator, with the owner on the ruleset bypass list, and
  registered with `jchaosctl release-verify`, [section 5.4.1](jobs-and-scheduling.md#541-release-schedule)), and never
  moves or deletes a tag. Branch protection on `master`, a `release/*` branch ruleset, and a tag ruleset ([section 10.2](configuration-and-operations.md#102-deployment))
  back this up on the GitHub side, with the owner (PAT mode) or the App (App mode) on their bypass list.
* **Ruleset bypass (App mode)**: an App cannot be the repository owner, so the rulesets of the `master` branch, the
  `release/*` branches and the tags apply to it. The App must therefore be added as a **bypass actor** (`always`) of all
  three rulesets, next to Repository Admin. Otherwise merging through the API and creating release branches and tags
  can be rejected. `doctor` cannot read rulesets, so the stage-to-production promotion requires this to be in place
  ([section 10.2](configuration-and-operations.md#102-deployment)). The bypass actor does not widen what the daemon does,
  because the Gateway's ref allowlist is unchanged.
* **Untrusted job repository**: the worktree and its git metadata are writable by the agent, so the daemon never runs git
  inside them and never reads agent-controlled git configuration. Commits arrive as a bundle, are fetched into a
  daemon-owned intake repository, and are verified there with plumbing only. Every daemon git call goes through a hardened
  command factory, and git 2.45.1 or later is required ([section 9.1](workspaces-and-git.md#91-trust-boundary-the-job-repository-belongs-to-the-agent)).
* **Untrusted agent output**: `result.json` is schema-validated, and the delivered commits are path-checked in the intake repository before they reach the mirror or are pushed ([section 8.2](pull-request-lifecycle.md#82-opening-a-pr)).
  Upstream commit messages, JBS content (which the agent fetches itself), and CI logs are treated as data, with the
  skills instructing agents to ignore embedded instructions (prompt-injection hygiene). The prompt templates contain no
  candidate text. Because `bob run` pre-approves every tool, the container (rootless, no GitHub credentials,
  egress limited to the allowlist proxy, read-only root filesystem) is the sandbox, and a hijacked agent can at worst damage its own
  worktree and `/workspace/job` directory, and spend Bob budget up to its `--max-turns` and `--max-cost` caps.
* **Skills and prompts are immutable image content**: they are baked into the image (`/workspace/skills`,
  `/opt/jchaos/prompts`) and mounted from no host directory, so a job cannot change the instructions of a later job, and a
  change to them is a new image tag ([section 7.1](agent-containers.md#71-image)).
* **Network egress**: agent containers join an internal Podman network with no direct route out. Their only
  egress is the allowlist HTTPS proxy container run by the operator (attached to the internal network and to an external one,
  CONNECT only, `proxy.allowed-hosts`), reached through `HTTPS_PROXY` ([section 7.2](agent-containers.md#network-egress)).
  The proxy publishes no host port and never binds to `0.0.0.0`, and all upstream TLS is verified end to end because
  CONNECT only tunnels. The `release` container has **no network** (`--network none`).
* **Container isolation**: containers run under **rootless Podman**, driven through the `podman` CLI.
  There is no privileged daemon or socket and no `docker` group membership, so a container escape lands in an
  unprivileged user account rather than root.
* **No listeners**: the daemon opens no network port, so there is nothing to bind to `0.0.0.0`. The egress proxy is a separate operator-run container, not part of the daemon. No Quarkus HTTP extension is on the classpath (and `quarkus.http.host-enabled` is not set), and no management, health, or metrics endpoint is enabled.
* **TLS and certificates**: all outbound calls use HTTPS with verification on and explicit timeouts. No call disables certificate verification.
* **Secrets in logs**: logs and `events` never contain tokens. The logger redacts values of known secret variables, and
  `agent.log` is scanned for them before it is attached to any GitHub comment.
* **Single identity**: the daemon uses one GitHub identity: the owner in PAT mode, `<slug>[bot]` in App mode. GitHub does not
  allow a token owner (or an App) to approve its own PR, so the reviewer verdict is recorded as a PR review comment plus
  the `review:approved` label, and branch protection on `master`
  must **not** require an approving review from a second account. The Merge Gate ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)) is the enforcement point.
  The daemon recognises its own reviews by the login of that identity (`GET /user` in PAT mode, `GET /app` in App mode).
* **CI waiver (the one place an agent can loosen a gate)**: the `ci-assess` agent can only *recommend* that failed tests are unrelated to a
  PR. The daemon decides ([section 8.3.1](pull-request-lifecycle.md#831-ci-assessment-and-the-ci-waiver)), and the effect of a wrong decision is
  bounded by construction: only test jobs can be waived (a build failure never is), only at `HIGH` confidence by default, only when
  the agent's job list equals the failed jobs reported by GitHub and each quoted log excerpt occurs verbatim in the log the Gateway
  downloaded (an invented quotation is refused), checked against a private daemon-owned copy under `$JCHAOS_HOME/ci-evidence/` and never against the
  `ci-failure.log` in the agent-writable job directory, only for at most `ci.waiver.max-failed-jobs` jobs, only for the one head SHA and CI run
  assessed (any new push voids it), and only on a PR that the reviewer already approved (G1). The agent has no GitHub access and cannot set the
  `ci:safe-to-merge` label. The label is a mirror that the Merge Gate never reads, since human labels are ignored. The inputs it reads
  (CI logs, test sources, the diff, the upstream commit) are untrusted and may try to inject instructions, so the skill tells the agent to ignore them, and the daemon
  checks above do not depend on the agent being uncompromised. The residual risk is a PR that merges with a real regression that a
  test would have caught. It is accepted for this experiment, and a later release still has to pass CI with **no** waiver
  ([section 5.4](jobs-and-scheduling.md#54-release-and-tagging)). `ci.waiver.enabled=false` removes the feature.
* **CI trust boundary**: the build and test gate runs on GitHub-hosted ephemeral runners, never on the daemon host. The
  workflow definition executed for a PR is the one in the PR branch, so the path check in [section 8.2](pull-request-lifecycle.md#82-opening-a-pr) (no `.github/`
  changes) is what keeps the gate untampered. `release/*` branches point at existing `master` commits, so they run the
  `master` workflow definition, and `release-prep/*` branches carry only the daemon's own two-line version edit, checked before merge ([section 8.3](pull-request-lifecycle.md#83-review-and-the-merge-gate)). The repository must hold no secrets other than the optional
  `JDK_SUBMIT_*` selectors, and the default `GITHUB_TOKEN` permission must stay read-only.
* **Kill switches**: `PAUSE` file, `jchaos-paused` label, `jchaosctl pause`, and `jchaosctl cancel <bug>`. These are the
  only human controls honoured, in both modes. Human labels and comments on candidates and PRs are ignored, so
  a third party who can comment on the repository cannot steer the daemon.
* **Stage mode**: with `jchaos.mode=stage` (the default) the GitHub Gateway refuses every push, PR, review, merge, branch,
  and tag operation, in addition to the watcher and dispatcher not requesting them ([section 3.5.4](daemon-design.md#354-restrictions-in-stage-mode)).
  Only `triage` containers run, and they have the same isolation as any other agent container.
* **Dependency hygiene**: the daemon is built with Maven against the Quarkus platform BOM, which pins all managed dependency versions. The few extra dependencies (SQLite JDBC driver, Flyway, JSON Schema validator) are pinned explicitly, the resolved set is locked and scanned for vulnerabilities with Trivy after each build and before each deployment (`jchaos/scripts/scan-deps.sh`, [development guide](../development.md#35-dependency-scan)), and the Quarkus platform is kept on the latest supported release. The daemon is run on Java 25 (LTS) or newer.
