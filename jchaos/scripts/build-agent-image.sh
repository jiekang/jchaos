#!/usr/bin/env bash
# Builds the real agent image (architecture 7.1, 7.2.3; implementation guide 13.6 WP7.1).
#
# Usage: jchaos/scripts/build-agent-image.sh [--check]
#
# Checks everything that `podman build` cannot report in a readable way, then builds jchaos/docker/Dockerfile.agent with
# the context jchaos/ and tags the image jchaos-agent:<bob-version>-<YYYYMMDD>.<n> (n counts the images of that day that
# already exist, starting at 1). The tag is what goes into `image.tag` in jchaos.properties. `--check` runs the checks
# and prints the tag it would use, without building.
#
# The operator's inputs (see jchaos/docker/SHA256SUMS and architecture 7.2.3):
#   jchaos/docker/boot-jdk.tar.gz, jchaos/docker/jtreg.zip, jchaos/docker/ccache.tar.xz  with their checksums in SHA256SUMS
#   jchaos/bobshell/                                       the Bob Shell install (bin/bob, or <name>/bin/bob)
#   registry.fedoraproject.org/fedora-minimal is used by default (no login required); to override pass BASE_IMAGE
# Environment: BASE_IMAGE overrides the pinned base image of Dockerfile.agent (for a trial or after a digest refresh).
#
# Bob runs here only for `bob --version`, with a throwaway HOME and no key. It needs Node 22.15 or later on this host;
# without a usable `node` the version is read from the install's package.json instead (the Dockerfile checks it again
# against the Bob inside the image).

set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
check_only=false
case "${1:-}" in
    "") ;;
    --check) check_only=true ;;
    *)
        printf 'usage: %s [--check]\n' "$0" >&2
        exit 64
        ;;
esac

errors=0
problem() {
    printf 'ERROR: %s\n' "$*" >&2
    errors=$((errors + 1))
}

# 1. The tracked files of the build.
for f in docker/Dockerfile.agent docker/SHA256SUMS scripts/agent-entrypoint.sh scripts/release.sh \
    docker/prompts/triage.md docker/prompts/author.md docker/prompts/fix.md docker/prompts/review.md \
    docker/prompts/ci-assess.md; do
    [ -f "${root}/${f}" ] || problem "jchaos/${f} is missing from the checkout"
done
[ -d "${root}/skills" ] || problem "jchaos/skills/ is missing from the checkout"

# 2. The Boot JDK, jtreg and ccache: present, listed in SHA256SUMS, and matching.
declare -A source_hint=(
    [boot-jdk.tar.gz]="a Linux x64 JDK 11 tarball (for example Temurin 11)"
    [jtreg.zip]="the jtreg zip that make/conf/jib-profiles.js of the target tree names"
    [ccache.tar.xz]="the ccache-<version>-linux-x86_64.tar.xz release from https://github.com/ccache/ccache/releases"
)
sums="${root}/docker/SHA256SUMS"
for f in boot-jdk.tar.gz jtreg.zip ccache.tar.xz; do
    if [ ! -f "${root}/docker/${f}" ]; then
        problem "jchaos/docker/${f} is missing. Put ${source_hint[$f]} there under exactly this name."
        continue
    fi
    expected="$(sed -n "s/^\\([0-9a-f]\\{64\\}\\)  ${f//./\\.}\$/\\1/p" "${sums}" 2> /dev/null | head -n 1)"
    if [ -z "${expected}" ]; then
        problem "jchaos/docker/SHA256SUMS has no '<sha256>  ${f}' line. Add the publisher's checksum of the file."
        continue
    fi
    actual="$(sha256sum "${root}/docker/${f}" | cut -d' ' -f1)"
    if [ "${actual}" != "${expected}" ]; then
        problem "jchaos/docker/${f} does not match SHA256SUMS (expected ${expected}, got ${actual})."
    fi
done

# 3. The Bob Shell install: the directory itself, or exactly one subdirectory, holds a bin/bob that runs.
bob_dir=""
bob_version=""
if [ ! -d "${root}/bobshell" ]; then
    problem "jchaos/bobshell/ is missing. Place the Bob Shell install there (bin/bob, node_modules/, package.json)."
else
    candidates=()
    for d in "${root}/bobshell" "${root}"/bobshell/*/; do
        d="${d%/}"
        if [ -e "${d}/bin/bob" ]; then
            candidates+=("${d}")
        fi
    done
    if [ "${#candidates[@]}" -eq 0 ]; then
        problem "jchaos/bobshell/ holds no bin/bob (looked in bobshell/ and bobshell/<name>/)."
    elif [ "${#candidates[@]}" -gt 1 ]; then
        problem "jchaos/bobshell/ holds ${#candidates[@]} Bob Shell installs (${candidates[*]}); keep exactly one."
    else
        bob_dir="${candidates[0]}"
    fi
fi
if [ -n "${bob_dir}" ]; then
    if command -v node > /dev/null 2>&1 && node -e \
        'const [a, b] = process.versions.node.split(".").map(Number); process.exit(a > 22 || (a === 22 && b >= 15) ? 0 : 1)'; then
        scratch_home="$(mktemp -d)"
        if output="$(env -i PATH="${PATH}" HOME="${scratch_home}" "${bob_dir}/bin/bob" --version 2> /dev/null)"; then
            bob_version="$(printf '%s\n' "${output}" | head -n 1)"
        else
            problem "'${bob_dir}/bin/bob --version' failed: the install is not runnable (is node_modules/ complete?)."
        fi
        rm -rf "${scratch_home}"
    else
        package_json="${bob_dir}/node_modules/@ibm/bob/package.json"
        bob_version="$(sed -n 's/^[[:space:]]*"version":[[:space:]]*"\([^"]*\)".*/\1/p' "${package_json}" 2> /dev/null | head -n 1)"
        if [ -n "${bob_version}" ]; then
            printf 'NOTE: no usable node 22.15+ on this host; Bob version %s read from %s\n' "${bob_version}" "${package_json}" >&2
        else
            problem "no usable node 22.15+ on this host, and no version in ${package_json}."
        fi
    fi
    if [ -n "${bob_version}" ] && ! [[ "${bob_version}" =~ ^[0-9]+\.[0-9]+\.[0-9]+([.+-][0-9A-Za-z.-]+)?$ ]]; then
        problem "the Bob version '${bob_version}' is not a version number (first line of 'bob --version')."
    fi
fi

# 4. The base image: local, or reachable with a registry login.
base_image="${BASE_IMAGE:-$(sed -n 's/^ARG BASE_IMAGE=\(.*\)$/\1/p' "${root}/docker/Dockerfile.agent" 2> /dev/null | head -n 1)}"
if [ -z "${base_image}" ]; then
    problem "no base image: BASE_IMAGE is unset and Dockerfile.agent has no 'ARG BASE_IMAGE=' line."
elif ! podman image exists "${base_image}" 2> /dev/null; then
    registry="${base_image%%/*}"
    if [ "${registry}" = "registry.redhat.io" ] && ! podman login --get-login registry.redhat.io > /dev/null 2>&1; then
        problem "not logged in to registry.redhat.io. Run 'podman login registry.redhat.io' with a Red Hat account, or use the default registry.access.redhat.com base image (no login required)."
    fi
fi

if [ "${errors}" -gt 0 ]; then
    printf 'build-agent-image: %d problem(s), nothing was built\n' "${errors}" >&2
    exit 1
fi

# 5. The tag: <bob-version>-<date>.<n>, the first n for which no local image exists.
date_part="$(date -u +%Y%m%d)"
n=1
while podman image exists "jchaos-agent:${bob_version}-${date_part}.${n}" 2> /dev/null; do
    n=$((n + 1))
done
tag="${bob_version}-${date_part}.${n}"

if [ "${check_only}" = true ]; then
    printf 'build-agent-image: checks passed, would build jchaos-agent:%s from %s (Bob %s in %s)\n' \
        "${tag}" "${base_image}" "${bob_version}" "${bob_dir}"
    exit 0
fi

podman build \
    --file "${root}/docker/Dockerfile.agent" \
    --build-arg "BASE_IMAGE=${base_image}" \
    --build-arg "BOB_VERSION=${bob_version}" \
    --tag "jchaos-agent:${tag}" \
    "${root}"

printf 'build-agent-image: built jchaos-agent:%s. Set image.tag=%s in jchaos.properties.\n' "${tag}" "${tag}"
