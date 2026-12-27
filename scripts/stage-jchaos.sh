#!/usr/bin/env bash
# Build host half of the install or reinstall of the jchaos daemon and its agents (docs/local-runbook.md, sections 1 and 2).
#
# Usage: jchaos/scripts/stage-jchaos.sh [--daemon] [--agent] [--proxy] [--agent-tag <tag>]
#
# Run as your own user on the host that has the checkout of the `jchaos` branch. It builds the chosen components and
# copies them, with install-jchaos.sh, into a new world-readable directory /tmp/jchaos-stage.XXXXXX. It then prints the
# command to run next. Nothing secret is copied. Finish on the host that runs the service (the service account cannot
# read your checkout, so the install script is taken from the staging directory):
#   machinectl shell jchaos@.host /tmp/jchaos-stage.XXXXXX/install-jchaos.sh
#
# Components (any combination; with none of the flags all three are staged):
#   --daemon           the daemon fast-jar (daemon/target/quarkus-app) and systemd/jchaosd.service
#   --agent            a new agent image (scripts/build-agent-image.sh)
#   --proxy            the proxy image jchaos-proxy:1, proxy/allowed-hosts.txt and systemd/jchaos-proxy.service
#   --agent-tag <tag>  stage the existing local image jchaos-agent:<tag> instead of building one (implies --agent)
# Needs: a JDK 25 or newer for Maven (--daemon), Podman, and the inputs of scripts/build-agent-image.sh (--agent).

set -euo pipefail

usage() {
    printf 'usage: %s [--daemon] [--agent] [--proxy] [--agent-tag <tag>]\n' "$0" >&2
    exit 64
}

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
do_daemon=false
do_agent=false
do_proxy=false
agent_tag=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        --daemon) do_daemon=true ;;
        --agent) do_agent=true ;;
        --proxy) do_proxy=true ;;
        --agent-tag)
            [ "$#" -ge 2 ] && [ -n "$2" ] || usage
            agent_tag="$2"
            do_agent=true
            shift
            ;;
        *) usage ;;
    esac
    shift
done
if [ "${do_daemon}${do_agent}${do_proxy}" = falsefalsefalse ]; then
    do_daemon=true
    do_agent=true
    do_proxy=true
fi

cd "${root}"
components=""
for c in daemon agent proxy; do
    var="do_${c}"
    [ "${!var}" = true ] && components="${components:+${components},}${c}"
done

# 1. The daemon (fast-jar in daemon/target/quarkus-app/).
if [ "${do_daemon}" = true ]; then
    (cd daemon && ./mvnw -B -ntp package -DskipTests)
fi

# 2. The agent image: a new one, or the one named by --agent-tag.
if [ "${do_agent}" = true ]; then
    if [ -z "${agent_tag}" ]; then
        scripts/build-agent-image.sh --check
        build_log="$(mktemp)"
        trap 'rm -f "${build_log}"' EXIT
        scripts/build-agent-image.sh | tee "${build_log}"
        agent_tag="$(sed -n 's/^build-agent-image: built jchaos-agent:\(.*\)\. Set image\.tag=.*/\1/p' "${build_log}" | tail -n 1)"
        [ -n "${agent_tag}" ] || {
            printf 'stage-jchaos: cannot read the image tag from the output of build-agent-image.sh\n' >&2
            exit 1
        }
    fi
    podman image exists "localhost/jchaos-agent:${agent_tag}" || {
        printf 'stage-jchaos: image localhost/jchaos-agent:%s does not exist\n' "${agent_tag}" >&2
        exit 1
    }
fi

# 3. The proxy image (the tag is the one in systemd/jchaos-proxy.service).
if [ "${do_proxy}" = true ]; then
    podman build -f proxy/Containerfile -t jchaos-proxy:1 proxy
fi

# 4. The staging directory.
stage="$(mktemp -d /tmp/jchaos-stage.XXXXXX)"
cp -a scripts/install-jchaos.sh "${stage}/"
printf 'COMPONENTS=%s\n' "${components}" > "${stage}/stage.env"
if [ "${do_daemon}" = true ]; then
    cp -a daemon/target/quarkus-app "${stage}/app"
    cp -a systemd/jchaosd.service "${stage}/"
fi
if [ "${do_agent}" = true ]; then
    podman save -o "${stage}/agent.tar" "localhost/jchaos-agent:${agent_tag}"
    printf 'AGENT_TAG=%s\n' "${agent_tag}" >> "${stage}/stage.env"
fi
if [ "${do_proxy}" = true ]; then
    cp -a proxy/allowed-hosts.txt systemd/jchaos-proxy.service "${stage}/"
    podman save -o "${stage}/proxy.tar" localhost/jchaos-proxy:1
fi
chmod 755 "${stage}"
chmod -R a+rX "${stage}"

printf 'stage-jchaos: staged %s%s in %s\n' "${components}" "${agent_tag:+ (jchaos-agent:${agent_tag})}" "${stage}"
printf 'Next, on the service host: machinectl shell jchaos@.host %s/install-jchaos.sh\n' "${stage}"
printf 'Delete %s when the install is done.\n' "${stage}"
