#!/usr/bin/env bash
# Service host half of the install or reinstall of the jchaos daemon and its agents (docs/local-runbook.md, sections 3 to 5).
#
# Usage: machinectl shell jchaos@.host /tmp/jchaos-stage.XXXXXX/install-jchaos.sh [--daemon] [--agent] [--proxy]
#
# Run it as the service account (`machinectl shell` gives it a user manager; a plain `sudo -iu jchaos` does not), from
# the staging directory that scripts/stage-jchaos.sh printed. The components to install are the flags given; with none,
# everything that was staged. A flag for a component that was not staged is an error. The script is idempotent. On a
# running install it pauses the daemon and stops it (so no job runs while a component is replaced), installs the
# components, starts the daemon again, runs the doctor and resumes:
#   --daemon  replaces $JCHAOS_HOME/app and installs jchaosd.service
#   --agent   loads the agent image and sets jchaos.image.tag in $JCHAOS_HOME/jchaos.properties
#   --proxy   loads the proxy image, installs the allowlist and jchaos-proxy.service, and restarts the proxy
# The two networks are created when missing. It never writes a secret: ~/.config/jchaos/jchaos.env must exist (runbook
# section 2); without it the components are installed but the services are not started.
# JCHAOS_HOME must be the home directory of the service account, because the units use %h.

set -euo pipefail

usage() {
    printf 'usage: %s [--daemon] [--agent] [--proxy]\n' "$0" >&2
    exit 64
}

stage="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
do_daemon=false
do_agent=false
do_proxy=false
for arg in "$@"; do
    case "${arg}" in
        --daemon) do_daemon=true ;;
        --agent) do_agent=true ;;
        --proxy) do_proxy=true ;;
        *) usage ;;
    esac
done

export JCHAOS_HOME="${JCHAOS_HOME:-${HOME}}"
[ "${JCHAOS_HOME}" = "${HOME}" ] || {
    printf 'install-jchaos: JCHAOS_HOME (%s) must be the home directory %s; the units use %%h\n' "${JCHAOS_HOME}" "${HOME}" >&2
    exit 1
}
umask 077

# The staged components, and the ones to install.
staged="$(sed -n 's/^COMPONENTS=\([a-z,]*\)$/\1/p' "${stage}/stage.env" 2> /dev/null | head -n 1)"
[ -n "${staged}" ] || {
    printf 'install-jchaos: no COMPONENTS in %s/stage.env\n' "${stage}" >&2
    exit 1
}
if [ "${do_daemon}${do_agent}${do_proxy}" = falsefalsefalse ]; then
    case ",${staged}," in *,daemon,*) do_daemon=true ;; esac
    case ",${staged}," in *,agent,*) do_agent=true ;; esac
    case ",${staged}," in *,proxy,*) do_proxy=true ;; esac
fi
for c in daemon agent proxy; do
    var="do_${c}"
    if [ "${!var}" = true ]; then
        case ",${staged}," in
            *,"${c}",*) ;;
            *)
                printf 'install-jchaos: %s was not staged (staged: %s)\n' "${c}" "${staged}" >&2
                exit 1
                ;;
        esac
    fi
done
required=()
[ "${do_daemon}" = true ] && required+=(app/quarkus-run.jar jchaosd.service)
[ "${do_agent}" = true ] && required+=(agent.tar)
[ "${do_proxy}" = true ] && required+=(proxy.tar allowed-hosts.txt jchaos-proxy.service)
for f in "${required[@]}"; do
    [ -e "${stage}/${f}" ] || {
        printf 'install-jchaos: %s is missing from %s\n' "${f}" "${stage}" >&2
        exit 1
    }
done
agent_tag=""
if [ "${do_agent}" = true ]; then
    agent_tag="$(sed -n 's/^AGENT_TAG=\([0-9A-Za-z._-]*\)$/\1/p' "${stage}/stage.env" | head -n 1)"
    [ -n "${agent_tag}" ] || {
        printf 'install-jchaos: no valid AGENT_TAG in %s/stage.env\n' "${stage}" >&2
        exit 1
    }
fi
systemctl --user show-environment > /dev/null 2>&1 || {
    printf 'install-jchaos: no systemd user manager; start this with `machinectl shell jchaos@.host`\n' >&2
    exit 1
}

jchaosctl() { java -Duser.timezone=UTC -jar "${JCHAOS_HOME}/app/quarkus-run.jar" "$@"; }
env_file="${HOME}/.config/jchaos/jchaos.env"
properties="${JCHAOS_HOME}/jchaos.properties"
paused=false
units=()

# 1. A running daemon: pause it, then stop it (waits for the shutdown grace of up to 11 minutes).
if systemctl --user is-active --quiet jchaosd.service; then
    jchaosctl pause 2> /dev/null && paused=true
    systemctl --user stop jchaosd.service
fi

# 2. The components.
podman network exists jchaos-agents || podman network create --internal --subnet 10.89.77.0/24 jchaos-agents
podman network exists jchaos-egress || podman network create jchaos-egress
install -d -m 0700 "${HOME}/.config/jchaos"
install -d "${HOME}/.config/systemd/user"
chmod 0700 "${JCHAOS_HOME}"

if [ "${do_daemon}" = true ]; then
    rm -rf "${JCHAOS_HOME}/app"
    install -d -m 0700 "${JCHAOS_HOME}/app"
    cp -a "${stage}/app/." "${JCHAOS_HOME}/app/"
    install -m 0644 "${stage}/jchaosd.service" "${HOME}/.config/systemd/user/"
    units+=(jchaosd.service)
fi
if [ "${do_agent}" = true ]; then
    podman load -i "${stage}/agent.tar"
    podman image exists "localhost/jchaos-agent:${agent_tag}"
    touch "${properties}"
    if grep -q '^jchaos\.image\.tag=' "${properties}"; then
        sed -i "s/^jchaos\\.image\\.tag=.*/jchaos.image.tag=${agent_tag}/" "${properties}"
    else
        printf 'jchaos.image.tag=%s\n' "${agent_tag}" >> "${properties}"
    fi
fi
if [ "${do_proxy}" = true ]; then
    podman load -i "${stage}/proxy.tar"
    install -m 0644 "${stage}/allowed-hosts.txt" "${HOME}/.config/jchaos/allowed-hosts.txt"
    install -m 0644 "${stage}/jchaos-proxy.service" "${HOME}/.config/systemd/user/"
    units+=(jchaos-proxy.service)
fi

# 3. Start, unless the secrets file is still to be written.
systemctl --user daemon-reload
if [ ! -f "${env_file}" ]; then
    printf 'install-jchaos: installed, but %s does not exist, so nothing was started.\n' "${env_file}" >&2
    printf 'Create it (mode 0600; GITHUB_API_KEY and BOB_API_KEY, runbook section 2), then run this script again.\n' >&2
    exit 1
fi
if [ "${#units[@]}" -gt 0 ]; then
    systemctl --user enable "${units[@]}"
fi
if [ "${do_proxy}" = true ]; then
    systemctl --user restart jchaos-proxy.service
fi
systemctl --user restart jchaosd.service

# 4. Check, and resume only after a passing doctor.
if (
    set -a
    . "${env_file}"
    set +a
    jchaosctl doctor
); then
    if [ "${paused}" = true ]; then
        jchaosctl resume 2> /dev/null
    fi
    printf 'install-jchaos: installed%s%s%s, and the doctor passes.\n' \
        "$([ "${do_daemon}" = true ] && printf ' daemon')" \
        "$([ "${do_agent}" = true ] && printf ' agent(%s)' "${agent_tag}")" \
        "$([ "${do_proxy}" = true ] && printf ' proxy')"
    jchaosctl status 2> /dev/null
else
    printf 'install-jchaos: the doctor reported a failure; the components are installed%s. See runbook section 5.\n' \
        "$([ "${paused}" = true ] && printf ' and the daemon is still paused')" >&2
    exit 1
fi
