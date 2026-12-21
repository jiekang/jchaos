#!/usr/bin/env bash
# Entrypoint of the agent container (implementation guide 13.3.1, architecture 7.2).
#
# Runs as UID 1001 in /workspace, which holds everything the agent may touch: /workspace/jdk (the JDK checkout),
# /workspace/job (job input and output), /workspace/ccache (compiler cache) and /workspace/skills (the skills, read-only). For the `release` kind it runs release.sh
# and nothing else (no Bob, no secret). For the agent kinds it links the skills, runs `bob run` in /workspace with the
# fixed prompt of the kind, and, for `author` and `fix` jobs that made commits, creates /workspace/job/result.bundle with
# `git bundle create <base_sha>..HEAD` in /workspace/jdk. The `ci-assess` kind is a read-only analysis: it runs Bob like the
# other agent kinds and never makes a bundle (architecture 7.2.5). It writes no result.json: only the agent does, and the daemon
# validates it. The exit status is Bob's (or release.sh's). Bob's stderr goes to /workspace/job/agent.log and also to the
# container's own stderr: Bob reports an expired key or an outage there, not in bob.jsonl, and the daemon's classifier
# reads the container stderr (architecture 7.2.2, 7.5.4).
#
# Input (non-secret environment variables, set by the daemon):
#   JOB_KIND        triage | author | review | fix | ci-assess | release
#   BOB_MAX_TURNS   digits, from bob.max-turns.<kind>        (agent kinds)
#   BOB_MAX_COST    digits with an optional fraction, bob.max-cost.<kind>   (agent kinds)
# and the secret BOB_API_KEY (agent kinds), which Bob reads itself. It is never printed and never on a command line.
# For tests only: JCHAOS_ROOT (default /opt/jchaos), WORKSPACE_DIR (default /workspace), JDK_DIR (default
# ${WORKSPACE_DIR}/jdk), JOB_DIR (default ${WORKSPACE_DIR}/job).

set -euo pipefail

root="${JCHAOS_ROOT:-/opt/jchaos}"
workspace="${WORKSPACE_DIR:-/workspace}"
jdk_dir="${JDK_DIR:-${workspace}/jdk}"
job_dir="${JOB_DIR:-${workspace}/job}"

die() {
    printf 'agent-entrypoint: %s\n' "$*" >&2
    exit 64
}

kind="${JOB_KIND:-}"
case "${kind}" in
    triage | author | review | fix | ci-assess | release) ;;
    *) die "JOB_KIND must be triage, author, review, fix, ci-assess or release" ;;
esac

if [ "${kind}" = "release" ]; then
    exec "${root}/scripts/release.sh"
fi

[ -n "${BOB_API_KEY:-}" ] || die "BOB_API_KEY is empty"
[[ "${BOB_MAX_TURNS:-}" =~ ^[0-9]+$ ]] || die "BOB_MAX_TURNS must be digits"
[[ "${BOB_MAX_COST:-}" =~ ^[0-9]+(\.[0-9]+)?$ ]] || die "BOB_MAX_COST must be a number"

prompt="${root}/prompts/${kind}.md"
[ -f "${prompt}" ] || die "no prompt template for ${kind}"

# HOME is a tmpfs: the skills (/workspace/skills, baked into the image) are linked in, so that the checkout stays clean of agent files.
home="${HOME:?HOME is not set}"
mkdir -p "${home}/.bob"
ln -sfn "${workspace}/skills" "${home}/.bob/skills"

cd "${workspace}"

# stdout (the event stream) goes to bob.jsonl through fd 3, stderr through a pipe to tee: agent.log and container stderr.
# The pipeline ends only when tee has written everything, so no error line is lost when the entrypoint exits.
set +e
bob run --mode agent --trust --accept-license --format stream-json \
    --max-turns "${BOB_MAX_TURNS}" --max-cost "${BOB_MAX_COST}" \
    < "${prompt}" 3> "${job_dir}/bob.jsonl" 2>&1 >&3 3>&- | tee -a "${job_dir}/agent.log" >&2
status="${PIPESTATUS[0]}"
set -e

if [ "${status}" -ne 0 ] || { [ "${kind}" != "author" ] && [ "${kind}" != "fix" ]; }; then
    exit "${status}"
fi

# The commits reach the daemon as a bundle (architecture 9.1). base_sha comes from the daemon's own job.json, which
# the agent could have overwritten, so it is checked to be a full commit id before it reaches git.
base_sha="$(python3 -c '
import json, re, sys
value = json.load(open(sys.argv[1])).get("base_sha", "")
if not re.fullmatch(r"[0-9a-f]{40}", value):
    sys.exit(1)
print(value)
' "${job_dir}/job.json")" || die "job.json has no valid base_sha"

# The agent owns .git: no hook, no fsmonitor, no external helper may run, even in this container.
safe_git=(git -C "${jdk_dir}" -c core.hooksPath=/dev/null -c core.fsmonitor=false)

# CANNOT_BACKPORT and CI_UNRELATED make no commit, and git refuses to bundle an empty range.
if [ -n "$("${safe_git[@]}" rev-list --max-count=1 "${base_sha}..HEAD")" ]; then
    "${safe_git[@]}" bundle create --quiet "${job_dir}/result.bundle" "${base_sha}..HEAD" 2>> "${job_dir}/agent.log" ||
        die "git bundle create failed"
fi
exit 0
