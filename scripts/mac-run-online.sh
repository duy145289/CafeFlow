#!/usr/bin/env bash
# Mở CaféFlow ra Internet qua Cloudflare Quick Tunnel (miễn phí, không cần tài khoản).
# Khách quét QR và nhân viên dùng Web POS từ bất kỳ mạng nào, miễn là máy này đang chạy.
# Link *.trycloudflare.com đổi mỗi lần chạy, nên 12 mã QR được gắn lại theo link mới.
set -e
cd "$(dirname "$0")/.."
command -v cloudflared >/dev/null 2>&1 || { echo "Chưa có cloudflared. Cài bằng: brew install cloudflared"; exit 1; }

HTTP_PORT=8080
for arg in "$@"; do
  case "$arg" in --http-port=*) HTTP_PORT="${arg#--http-port=}" ;; esac
done

LOG="$(mktemp -t cafeflow-tunnel)"
cloudflared tunnel --no-autoupdate --url "http://localhost:${HTTP_PORT}" >"$LOG" 2>&1 &
TUNNEL_PID=$!
trap 'kill "$TUNNEL_PID" 2>/dev/null; rm -f "$LOG"' EXIT

URL=""
for _ in $(seq 1 60); do
  URL="$(grep -oE 'https://[a-z0-9-]+\.trycloudflare\.com' "$LOG" | head -1 || true)"
  [ -n "$URL" ] && break
  sleep 1
done
if [ -z "$URL" ]; then
  echo "Không tạo được tunnel:"; cat "$LOG"; exit 1
fi

echo "===================================================="
echo " Link Internet   : $URL"
echo " Web Nhân viên   : $URL/staff"
echo " (Tắt bằng Ctrl+C; lần chạy sau link sẽ khác)"
echo "===================================================="
./scripts/mac-run-server.sh --domain="$URL" "$@"
