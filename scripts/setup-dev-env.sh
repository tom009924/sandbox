#!/usr/bin/env bash
set -euo pipefail

# Unified, idempotent development environment setup for both
# Antigravity cloud VMs (.agents/environment.json) and local Dev Containers (.devcontainer/devcontainer.json).
#
# Usage:
#   bash scripts/setup-dev-env.sh          # Fast setup (Node deps + Gradle wrapper)
#   bash scripts/setup-dev-env.sh --warm   # Also pre-warm Gradle Detekt & API lint caches

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "${REPO_ROOT}"

WARM_GRADLE="${WARM_GRADLE:-false}"
for arg in "$@"; do
  case "${arg}" in
    --warm)
      WARM_GRADLE="true"
      ;;
    *)
      echo "Unknown option: ${arg}" >&2
      echo "Usage: bash scripts/setup-dev-env.sh [--warm]" >&2
      exit 1
      ;;
  esac
done

# Ensure nvm-managed Node.js is on PATH when running in non-interactive shells
for nvm_bin in "/opt/nvm/current/bin" "/usr/local/share/nvm/current/bin"; do
  if [ -d "${nvm_bin}" ] && [[ ":${PATH}:" != *":${nvm_bin}:"* ]]; then
    export PATH="${nvm_bin}:${PATH}"
  fi
done

echo "[setup-dev-env] Checking required runtimes..."
for cmd in java node npm; do
  if ! command -v "${cmd}" >/dev/null 2>&1; then
    echo "Error: required command '${cmd}' not found on PATH." >&2
    exit 1
  fi
done

java -version 2>&1 | head -n 1
echo "Node.js $(node -v) / npm $(npm -v)"

# Install Node dependencies idempotently
if [ -f "package-lock.json" ]; then
  if [ ! -d "node_modules" ] || [ "package-lock.json" -nt "node_modules" ]; then
    echo "[setup-dev-env] Installing Node dependencies (npm ci)..."
    npm ci --no-audit --no-fund
    touch node_modules
  else
    echo "[setup-dev-env] node_modules is already up to date."
  fi
fi

# Ensure Gradle wrapper is initialized
if [ -f "gradlew" ]; then
  echo "[setup-dev-env] Verifying Gradle wrapper..."
  ./gradlew --version >/dev/null
fi

# Optional: pre-warm Gradle caches for offline verification
if [ "${WARM_GRADLE}" = "true" ] && [ -f "gradlew" ]; then
  echo "[setup-dev-env] Pre-warming Gradle caches (:detekt :lintOpenApi :lintAsyncApi)..."
  ./gradlew :detekt :lintOpenApi :lintAsyncApi --no-daemon
fi

echo "[setup-dev-env] Done."
