#!/usr/bin/env bash
# One-shot deployment of the Mote backend to a Raspberry Pi over Tailscale SSH.
#
# Usage:
#   ./scripts/deploy.sh                 # deploy code + deps + user systemd service
#   ./scripts/deploy.sh --with-env      # also copy local backend/.env (secrets)
#
# Overridable environment:
#   PI_HOST=100.113.13.62  PI_USER=lijs  REMOTE_DIR=/home/lijs/mote-agent
#   MOTE_PORT=8787         SERVICE_NAME=mote-agent
set -euo pipefail

PI_HOST="${PI_HOST:-100.113.13.62}"
PI_USER="${PI_USER:-lijs}"
MOTE_PORT="${MOTE_PORT:-8787}"
SERVICE_NAME="${SERVICE_NAME:-mote-agent}"
NODE_VERSION="${NODE_VERSION:-22.19.0}"
WITH_ENV=0
for arg in "$@"; do
    case "$arg" in
        --with-env) WITH_ENV=1 ;;
        -h|--help)
            grep '^#' "$0" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *) echo "unknown argument: $arg" >&2; exit 2 ;;
    esac
done

BACKEND_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SSH_TARGET="${PI_USER}@${PI_HOST}"
SSH_OPTS=(-o BatchMode=yes -o ConnectTimeout=10)

log() { printf '\n\033[1;34m==> %s\033[0m\n' "$*"; }
fail() { printf '\033[1;31mERROR: %s\033[0m\n' "$*" >&2; exit 1; }

log "checking SSH to ${SSH_TARGET}"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" 'echo "connected: $(hostname) ($(uname -m))"' \
    || fail "cannot SSH to ${SSH_TARGET}. Check Tailscale and SSH keys."

REMOTE_HOME="$(ssh "${SSH_OPTS[@]}" "$SSH_TARGET" 'printf %s "$HOME"')"
REMOTE_DIR="${REMOTE_DIR:-${REMOTE_HOME}/mote-agent}"
REMOTE_BACKEND="${REMOTE_DIR}/backend"
REMOTE_USER="$(ssh "${SSH_OPTS[@]}" "$SSH_TARGET" 'id -un')"
REMOTE_GROUP="$(ssh "${SSH_OPTS[@]}" "$SSH_TARGET" 'id -gn')"

log "installing uv on the Pi if needed"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" '
    export PATH="$HOME/.local/bin:$PATH"
    if ! command -v uv >/dev/null 2>&1; then
        curl -LsSf https://astral.sh/uv/install.sh | sh
    fi
    command -v uv
    uv --version
'

log "installing Node.js ${NODE_VERSION} on the Pi if needed"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
    set -e
    export PATH=\"\$HOME/.local/node/bin:\$HOME/.local/bin:\$PATH\"
    if ! command -v node >/dev/null 2>&1 || [ \"\$(node -p 'process.versions.node.split(\".\")[0]')\" -lt 22 ]; then
        mkdir -p \"\$HOME/.local\"
        cd \"\$HOME/.local\"
        curl -fsSLO 'https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-arm64.tar.xz'
        tar -xJf 'node-v${NODE_VERSION}-linux-arm64.tar.xz'
        ln -sfn \"\$HOME/.local/node-v${NODE_VERSION}-linux-arm64\" \"\$HOME/.local/node\"
        rm -f 'node-v${NODE_VERSION}-linux-arm64.tar.xz'
    fi
    node --version
    npm --version
"

log "syncing backend/ to ${REMOTE_BACKEND}"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "mkdir -p '${REMOTE_BACKEND}' '${REMOTE_BACKEND}/data' && chmod 700 '${REMOTE_BACKEND}/data'"
rsync -az --delete \
    --exclude '.venv' \
    --exclude 'data' \
    --exclude '.env' \
    --exclude '__pycache__' \
    --exclude '.pytest_cache' \
    --exclude '.ruff_cache' \
    --exclude 'node_modules' \
    --exclude 'dist' \
    "${BACKEND_DIR}/" "${SSH_TARGET}:${REMOTE_BACKEND}/"

if [[ "$WITH_ENV" == "1" ]]; then
    [[ -f "${BACKEND_DIR}/.env" ]] || fail "--with-env requested but ${BACKEND_DIR}/.env is missing"
    log "copying local .env (secrets) to the Pi"
    rsync -az --chmod=600 "${BACKEND_DIR}/.env" "${SSH_TARGET}:${REMOTE_BACKEND}/.env"
else
    log "ensuring remote .env exists"
    ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
        cd '${REMOTE_BACKEND}'
        if [ ! -f .env ]; then
            cp .env.example .env
            chmod 600 .env
            echo 'created .env from .env.example: fill in OPENCODE_API_KEY and MOTE_AUTH_TOKEN'
        else
            chmod 600 .env
            echo '.env already present; left unchanged'
        fi
    "
fi

log "building the Pi engine"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
    set -e
    export PATH=\"\$HOME/.local/node/bin:\$HOME/.local/bin:\$PATH\"
    cd '${REMOTE_BACKEND}/pi_engine'
    npm ci --no-audit --no-fund
    npm run build
    npm prune --omit=dev --no-audit --no-fund
    test -f dist/server.js
    echo 'pi engine built'
"

log "installing Python dependencies with uv"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
    set -e
    export PATH=\"\$HOME/.local/bin:\$PATH\"
    cd '${REMOTE_BACKEND}'
    uv sync --frozen --no-dev
    test -x .venv/bin/uvicorn
"

log "enabling linger so the user service starts at boot"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" '
    if ! loginctl show-user "$USER" -p Linger 2>/dev/null | grep -q "Linger=yes"; then
        loginctl enable-linger "$USER" || echo "WARN: could not enable linger; service may not start at boot"
    fi
    loginctl show-user "$USER" -p Linger
'

log "rendering and installing user systemd unit"
RENDERED="$(mktemp)"
trap 'rm -f "$RENDERED"' EXIT
sed \
    -e "s|%h/mote-agent/backend|${REMOTE_BACKEND}|g" \
    -e "s|--port 8787|--port ${MOTE_PORT}|g" \
    "${BACKEND_DIR}/systemd/mote-agent.service" > "$RENDERED"
scp -q "${SSH_OPTS[@]}" "$RENDERED" "${SSH_TARGET}:/tmp/${SERVICE_NAME}.service"
ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "
    set -e
    mkdir -p \"\$HOME/.config/systemd/user\"
    mv \"/tmp/${SERVICE_NAME}.service\" \"\$HOME/.config/systemd/user/${SERVICE_NAME}.service\"
    export XDG_RUNTIME_DIR=\"/run/user/\$(id -u)\"
    systemctl --user daemon-reload
    systemctl --user enable '${SERVICE_NAME}.service'
    systemctl --user restart '${SERVICE_NAME}.service'
"

log "waiting for /health on the Pi"
HEALTH=""
for _ in $(seq 1 40); do
    if HEALTH="$(ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "curl -fsS --max-time 3 http://127.0.0.1:${DOT_PORT}/health" 2>/dev/null)"; then
        break
    fi
    sleep 1
done
[[ -n "$HEALTH" ]] || {
    ssh "${SSH_OPTS[@]}" "$SSH_TARGET" "export XDG_RUNTIME_DIR=/run/user/\$(id -u); systemctl --user status '${SERVICE_NAME}.service' --no-pager -l || true; journalctl --user -u '${SERVICE_NAME}.service' -n 50 --no-pager || true" || true
    fail "service did not become healthy"
}
printf '%s\n' "$HEALTH"

log "deployment complete"
echo "WebSocket: ws://${PI_HOST}:${DOT_PORT}/ws (Authorization: Bearer <token>)"
echo "Service:   ssh ${SSH_TARGET} 'export XDG_RUNTIME_DIR=/run/user/\\$(id -u); systemctl --user status ${SERVICE_NAME}'"
