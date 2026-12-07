#!/bin/bash
# Start relay_server.py + Cloudflare Quick Tunnel inside Muse Secure VM.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
PORT="${HOUSE_RELAY_PORT:-8787}"

python3 "$DIR/relay_server.py" --host 127.0.0.1 --port "$PORT" &
RELAY_PID=$!
trap 'kill "$RELAY_PID" 2>/dev/null || true' EXIT

sleep 1

if ! command -v cloudflared >/dev/null 2>&1; then
  echo "cloudflared が見つかりません。"
  echo "Tailscale Funnel 等で http://127.0.0.1:${PORT} を HTTPS 公開するか、cloudflared を導入してください。"
  wait "$RELAY_PID"
  exit 0
fi

echo "Cloudflare Quick Tunnel を起動します（表示される https://*.trycloudflare.com をハウスのブリッジ設定に入力してください）..."
cloudflared tunnel --url "http://127.0.0.1:${PORT}"
