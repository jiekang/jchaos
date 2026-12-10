#!/usr/bin/env bash
# Release verification, run by the `release` job in the container (implementation guide 13.3.3, architecture 5.4).
#
# Runs in the detached worktree of the release branch (/workspace/jdk), with no Bob, no secret and no network. It checks
# that make/autoconf/version-numbers carries the scheduled version and date, runs `configure` and `make images`, and
# checks that the built java reports the scheduled version. Everything goes to /workspace/job/release.log, whose first line is
# `RESULT: PASS` or `RESULT: FAIL <reason code>`. Exit status: 0 on pass, 1 on failure.
#
# Input (non-secret environment variables, set by the daemon):
#   RELEASE_VERSION  the scheduled version, 11.0.<update>
#   RELEASE_DATE     the scheduled date, YYYY-MM-DD
#   JOBS             optional, the make parallelism (limits.build-jobs)
# For tests only: WORKSPACE_DIR (default /workspace), JDK_DIR (default ${WORKSPACE_DIR}/jdk) and JOB_DIR (default
# ${WORKSPACE_DIR}/job).
#
# Reason codes: BAD_INPUT, VERSION_MISMATCH, CONFIGURE_FAILED, BUILD_FAILED, JAVA_MISSING, JAVA_VERSION_MISMATCH,
# SCRIPT_ERROR.

set -euo pipefail

workspace="${WORKSPACE_DIR:-/workspace}"
jdk_dir="${JDK_DIR:-${workspace}/jdk}"
job_dir="${JOB_DIR:-${workspace}/job}"
log="${job_dir}/release.log"
body="$(mktemp)"
result=""

# The result line must come first, but it is known only at the end: the output is collected in $body and the log is
# assembled once, whatever way the script ends.
finish() {
    local status=$?
    if [ -z "${result}" ]; then
        result="FAIL SCRIPT_ERROR"
        status=1
    fi
    { printf 'RESULT: %s\n' "${result}"; cat "${body}"; } > "${log}"
    rm -f "${body}"
    exit "${status}"
}
trap finish EXIT

note() {
    printf '%s\n' "$*" >> "${body}"
}

fail() {
    local reason="$1"
    shift
    note "$*"
    result="FAIL ${reason}"
    exit 1
}

# Runs a command with its output appended to the log. Returns its exit status.
logged() {
    "$@" >> "${body}" 2>&1
}

version="${RELEASE_VERSION:-}"
date="${RELEASE_DATE:-}"
if ! [[ "${version}" =~ ^11\.0\.[0-9]+$ ]]; then
    fail BAD_INPUT "RELEASE_VERSION must be 11.0.<update>, got '${version}'"
fi
if ! [[ "${date}" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]]; then
    fail BAD_INPUT "RELEASE_DATE must be YYYY-MM-DD, got '${date}'"
fi
update="${version##*.}"
note "release ${version} dated ${date}"

# 1. The tree must carry the scheduled version and date (the version-bump PR puts them there, architecture 5.4.2).
numbers="${jdk_dir}/make/autoconf/version-numbers"
if [ ! -f "${numbers}" ]; then
    fail VERSION_MISMATCH "${numbers} does not exist"
fi
value_of() {
    sed -n "s/^$1=\\([^[:space:]#]*\\).*/\\1/p" "${numbers}" | head -n 1
}
tree_update="$(value_of DEFAULT_VERSION_UPDATE)"
tree_date="$(value_of DEFAULT_VERSION_DATE)"
note "version-numbers: DEFAULT_VERSION_UPDATE=${tree_update} DEFAULT_VERSION_DATE=${tree_date}"
if [ "${tree_update}" != "${update}" ] || [ "${tree_date}" != "${date}" ]; then
    fail VERSION_MISMATCH \
        "expected DEFAULT_VERSION_UPDATE=${update} and DEFAULT_VERSION_DATE=${date}"
fi

# 2. configure and make images.
cd "${jdk_dir}"
note "== configure"
logged bash ./configure || fail CONFIGURE_FAILED "configure failed"
note "== make images"
if [ -n "${JOBS:-}" ]; then
    logged make "JOBS=${JOBS}" images || fail BUILD_FAILED "make images failed"
else
    logged make images || fail BUILD_FAILED "make images failed"
fi

# 3. The built java must report the scheduled version. `java -version` prints, for example,
# `openjdk version "11.0.34" 2027-01-19`; a suffix after the version (`-internal`, `+<build>`) is allowed, any other
# difference is not.
java_candidates=("${jdk_dir}"/build/*/images/jdk/bin/java)
if [ ! -x "${java_candidates[0]}" ] || [ "${#java_candidates[@]}" -ne 1 ]; then
    fail JAVA_MISSING "expected exactly one build/*/images/jdk/bin/java, found ${#java_candidates[@]}"
fi
java_bin="${java_candidates[0]}"
note "== ${java_bin} -version"
java_output="$("${java_bin}" -version 2>&1)" || {
    note "${java_output}"
    fail JAVA_MISSING "java -version failed"
}
note "${java_output}"
reported="$(printf '%s\n' "${java_output}" | sed -n '1s/^[^"]*"\([^"]*\)".*/\1/p')"
core="${reported%%[-+]*}"
if [ "${core}" != "${version}" ]; then
    fail JAVA_VERSION_MISMATCH "java reports '${reported}', expected ${version}"
fi

note "java reports ${reported}: matches ${version}"
result="PASS"
