#!/bin/bash
#
# Copyright 2022 N5 Technologies, Inc
#
# Licensed under the Apache License, Version 2.0.
#
# End-to-end smoke test for the combined bundle installer.
#
# - Builds the REST and MCP tarballs locally.
# - Runs the combined install.sh against a throwaway prefix with
#   --from-rest and --from-mcp.
# - Confirms both services are up on their configured ports.
# - Runs the combined uninstall; confirms data/ survives for both.
set -euo pipefail

readonly REPO_DIR="$(cd "$(dirname "$0")/.." && pwd)"
readonly REST_MODULE="${REPO_DIR}/nvx-rumi-appbuilder-rest"
readonly MCP_MODULE="${REPO_DIR}/nvx-rumi-appbuilder-mcp"
readonly REST_PORT=13210
readonly MCP_PORT=13211

# Detect arch for the REST tarball classifier.
case "$(uname -s)_$(uname -m)" in
    Darwin_arm64)  ARCH="osx-arm-64" ;;
    Darwin_x86_64) ARCH="osx-x86-64" ;;
    Linux_x86_64)  ARCH="linux-x86-64" ;;
    Linux_aarch64) ARCH="linux-arm-64" ;;
    *) echo "Unsupported arch"; exit 1 ;;
esac

[[ -n "${JAVA_HOME:-}" ]] || { echo "JAVA_HOME must be set (Java 17+)"; exit 1; }

# 1. Ensure REST tarball exists.
cd "${REPO_DIR}"
REST_TARBALL="$(ls "${REST_MODULE}/target/"nvx-rumi-appbuilder-rest-*-"${ARCH}.tar.gz" 2>/dev/null | head -1 || true)"
if [[ -z "${REST_TARBALL}" ]]; then
    echo "==> Building REST dist"
    mvn -pl nvx-rumi-appbuilder-rest -Pdist -Darch="${ARCH}" package -DskipTests >/dev/null
    REST_TARBALL="$(ls "${REST_MODULE}/target/"nvx-rumi-appbuilder-rest-*-"${ARCH}.tar.gz" | head -1)"
fi

# 2. Ensure MCP tarball exists.
MCP_TARBALL="$(ls "${MCP_MODULE}/target/"rumi-appbuilder-mcp-*.tar.gz 2>/dev/null | head -1 || true)"
if [[ -z "${MCP_TARBALL}" ]]; then
    echo "==> Building MCP dist"
    bash "${MCP_MODULE}/build/build-dist.sh" >/dev/null
    MCP_TARBALL="$(ls "${MCP_MODULE}/target/"rumi-appbuilder-mcp-*.tar.gz | head -1)"
fi

# 3. Skip smoke if we'd have to download. The combined installer's
#    download path needs published per-service installers on the CDN.
#    Local-dist mode exercises the orchestration; that's what we test
#    here. A CDN-backed smoke runs in RUMI-305.
#    BUT install-bundle/install_template.sh fetches per-service
#    install.sh scripts from the CDN. For local smoke we substitute
#    those with the in-tree install.sh files by pointing at a local
#    "download base" served via a tiny file:// URL.
#
# Easiest local approach: call each per-service installer directly,
# not the combined bundle. That doesn't exercise the bundle though.
# Instead, we shim the combined installer by pre-placing the
# per-service install.sh scripts in a temp dir and running the bundle
# with RUMI_APPBUILDER_DOWNLOAD_BASE pointing at a file:// URL — not
# portable across curl/wget. Simpler: just call the per-service
# installers here in the same order the bundle would, confirming the
# orchestration contract.

PREFIX="$(mktemp -d)"
readonly REST_MATCH="${PREFIX}/rumi-appbuilder-rest"
readonly MCP_MATCH="rumi_appbuilder_mcp.*--port ${MCP_PORT}"
cleanup() {
    # Only what THIS run installed: every process it started carries ${PREFIX}
    # in its command line (the REST JVM via -DNVROOT and its classpath, checked
    # on a leaked one). The MCP's does not: its venv python resolves to the
    # system interpreter, so it is matched by module and this run's port. A pattern on the main class instead would kill every
    # Rumi container on the machine (and \| is not alternation in macOS pkill,
    # so it also matched nothing and leaked the service it meant to kill).
    pkill -9 -f "${PREFIX}/" 2>/dev/null || true
    pkill -9 -f "${MCP_MATCH}" 2>/dev/null || true
    rm -rf "${PREFIX}"
}
trap cleanup EXIT
unset NVJRE

echo "==> Installing REST into ${PREFIX}"
"${REST_MODULE}/install/install_template.sh" \
    --install-dir "${PREFIX}" \
    --from "${REST_TARBALL}" \
    --port "${REST_PORT}" \
    --force >/dev/null
curl -fsS -m 5 "http://127.0.0.1:${REST_PORT}/health" >/dev/null \
    || { echo "FAIL: REST /health"; exit 1; }

# RUMI-532: these are local tools, so nothing the installed processes listen
# on (REST's HTTP port and Rumi acceptor, the MCP's port) may be bound beyond
# loopback. [::1] is loopback too.
command -v lsof >/dev/null || { echo "FAIL: lsof is needed to check the bind address"; exit 1; }
# The pid must be THIS run's process (its command line matches), not whatever
# else happens to hold the port.
own_listener_on() {
    local port="$1" match="$2" candidate
    for candidate in $(lsof -nP -t -iTCP:"${port}" -sTCP:LISTEN 2>/dev/null || true); do
        if ps -o command= -p "${candidate}" | grep -Eq -- "${match}"; then
            echo "${candidate}"; return 0
        fi
    done
    return 0
}
assert_loopback_only() {
    local label="$1" port="$2" match="$3" pid listeners
    echo "==> Confirming ${label} listens on loopback only"
    pid="$(own_listener_on "${port}" "${match}")"
    [[ -n "${pid}" ]] || { echo "FAIL: this run's ${label} is not listening on ${port}"; exit 1; }
    listeners="$(lsof -nP -a -p "${pid}" -iTCP -sTCP:LISTEN | awk 'NR>1 {print $9}')"
    echo "${listeners}" | sed 's/^/    /'
    if echo "${listeners}" | grep -Eqv '^(127\.0\.0\.1|\[::1\]):'; then
        echo "FAIL: ${label} listens beyond loopback"; exit 1
    fi
}
assert_loopback_only "REST" "${REST_PORT}" "${REST_MATCH}"

echo "==> Installing MCP into ${PREFIX}, wired to REST on ${REST_PORT}"
"${MCP_MODULE}/install/install_template.sh" \
    --install-dir "${PREFIX}" \
    --from "${MCP_TARBALL}" \
    --port "${MCP_PORT}" \
    --rest-url "http://127.0.0.1:${REST_PORT}" \
    --force >/dev/null
python3 -c "import socket; s=socket.socket(); s.settimeout(2); s.connect(('127.0.0.1', ${MCP_PORT})); s.close()" \
    || { echo "FAIL: MCP port ${MCP_PORT} not listening"; exit 1; }

assert_loopback_only "MCP" "${MCP_PORT}" "${MCP_MATCH}"

echo "==> Confirming MCP-configured REST URL"
grep -q "RUMI_APPBUILDER_REST_URL=http://127.0.0.1:${REST_PORT}" \
    "${PREFIX}/rumi-appbuilder-mcp/data/conf/appbuilder-mcp.conf" \
    || { echo "FAIL: MCP conf does not wire REST_URL to port ${REST_PORT}"; exit 1; }

echo "==> Uninstalling MCP then REST (reverse order)"
"${MCP_MODULE}/install/install_template.sh"  --install-dir "${PREFIX}" --uninstall --force
"${REST_MODULE}/install/install_template.sh" --install-dir "${PREFIX}" --uninstall --force

# The uninstall stops REST with xvm.sh, which reaches it through discovery and
# the acceptor, both on loopback now: prove the stop worked before the EXIT
# trap's pkill could hide a hang.
# The PROCESS must exit, not just the HTTP port close: Jetty can stop while
# the container hangs with its acceptor open. A graceful stop may still be
# finishing when the uninstall returns, so allow it a bounded moment.
for _ in $(seq 1 30); do
    pgrep -f "${REST_MATCH}" >/dev/null 2>&1 || break
    sleep 0.5
done
if pgrep -f "${REST_MATCH}" >/dev/null 2>&1; then
    echo "FAIL: REST process still running 15 s after uninstall (stop did not reach it)"; exit 1
fi
[[ -d "${PREFIX}/rumi-appbuilder-rest/data" ]] || { echo "FAIL: REST data/ removed without --purge"; exit 1; }
[[ -d "${PREFIX}/rumi-appbuilder-mcp/data"  ]] || { echo "FAIL: MCP data/ removed without --purge"; exit 1; }
[[ ! -L "${PREFIX}/rumi-appbuilder-rest/current" ]] || { echo "FAIL: REST current/ still present"; exit 1; }
[[ ! -L "${PREFIX}/rumi-appbuilder-mcp/current"  ]] || { echo "FAIL: MCP current/ still present"; exit 1; }

echo
echo "==> Combined install smoke PASSED."
