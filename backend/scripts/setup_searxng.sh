#!/usr/bin/env bash
# Install a small self-hosted SearXNG instance for Dot on the Raspberry Pi.
#
# Usage:
#   ./scripts/setup_searxng.sh
#   SEARXNG_IMAGE=docker.m.daocloud.io/searxng/searxng:latest ./scripts/setup_searxng.sh
#
# The service listens on 127.0.0.1:8888 only; the Dot backend calls it locally.
set -euo pipefail

SEARXNG_DIR="${SEARXNG_DIR:-$HOME/searxng}"
SEARXNG_IMAGE="${SEARXNG_IMAGE:-searxng/searxng:latest}"
SEARXNG_PORT="${SEARXNG_PORT:-8888}"

command -v docker >/dev/null || { echo "docker is required" >&2; exit 1; }
mkdir -p "${SEARXNG_DIR}/config"
cd "${SEARXNG_DIR}"

if [[ ! -f config/settings.yml ]]; then
    SECRET="$(openssl rand -hex 32)"
    cat > config/settings.yml <<EOF
use_default_settings: true
server:
  secret_key: "${SECRET}"
  limiter: false
  image_proxy: false
  method: "GET"
search:
  formats:
    - html
    - json
  default_lang: "zh-CN"
  safe_search: 1
engines:
  - name: google
    disabled: true
  - name: google cse
    disabled: true
  - name: duckduckgo
    disabled: true
  - name: bing
    disabled: true
  - name: baidu
    disabled: true
  - name: 360search
    disabled: false
  - name: sogou
    disabled: false
EOF
    chmod 600 config/settings.yml
fi

cat > compose.yaml <<EOF
services:
  searxng:
    image: ${SEARXNG_IMAGE}
    container_name: searxng
    restart: unless-stopped
    ports:
      - "127.0.0.1:${SEARXNG_PORT}:8080"
    volumes:
      - ./config:/etc/searxng
    environment:
      - SEARXNG_BASE_URL=http://127.0.0.1:${SEARXNG_PORT}/
EOF

docker compose up -d
for _ in $(seq 1 30); do
    if curl -fsS --max-time 5 \
        "http://127.0.0.1:${SEARXNG_PORT}/search?q=test&format=json" >/dev/null; then
        echo "SearXNG ready on http://127.0.0.1:${SEARXNG_PORT}"
        exit 0
    fi
    sleep 1
done
echo "SearXNG did not become ready; check: docker logs searxng" >&2
exit 1
