#!/usr/bin/env bash
# Dependency vulnerability scan (security rules, section 7; implementation guide 13.2 and 13.7).
#
# Scans the packaged Quarkus fast-jar with Trivy and exits 1 on any HIGH or CRITICAL finding. Run it after
# `cd jchaos/daemon && ./mvnw -B -ntp verify`. It is a gate step, not part of the build, so the build stays offline.
#
# Usage: jchaos/scripts/scan-deps.sh [path-to-quarkus-app]
#   Default path: jchaos/daemon/target/quarkus-app
# Environment:
#   TRIVY_SEVERITY  severities that fail the scan (default HIGH,CRITICAL)
#   TRIVY_OFFLINE   set to 1 to reuse the cached databases and skip their update (default: update when stale)
# The first run downloads the vulnerability database and the Java index database into ~/.cache/trivy (about 3 GB).
# No project data is sent anywhere.
set -euo pipefail

here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
target="${1:-$here/../daemon/target/quarkus-app}"
severity="${TRIVY_SEVERITY:-HIGH,CRITICAL}"

if ! command -v trivy >/dev/null 2>&1; then
  echo "scan-deps: trivy is not on PATH" >&2
  exit 2
fi
if [ ! -d "$target/lib" ]; then
  echo "scan-deps: $target/lib not found; run './mvnw -B -ntp verify' in jchaos/daemon first" >&2
  exit 2
fi

args=(rootfs --scanners vuln --severity "$severity" --exit-code 1 --skip-version-check)
if [ "${TRIVY_OFFLINE:-0}" = "1" ]; then
  args+=(--skip-db-update --skip-java-db-update)
fi

trivy --version | head -1
exec trivy "${args[@]}" "$target"
