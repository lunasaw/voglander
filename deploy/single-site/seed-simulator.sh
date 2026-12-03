#!/usr/bin/env bash
# Invoke inside the backend container of a disposable simulator instance.
set -Eeuo pipefail
[[ "${VOG_SIMULATOR:-false}" == true ]] || { echo 'Simulator profile is not active' >&2; exit 2; }
[[ "${VOG_ADMIN_PASSWORD:-}" =~ ^[A-Za-z0-9_-]{16,}$ ]] || {
  echo 'For this acceptance script use a random hexadecimal simulator password' >&2; exit 2;
}
base=http://127.0.0.1:18181
token=$(printf '{"username":"admin","password":"%s"}' "$VOG_ADMIN_PASSWORD" | \
  curl -fsS -H 'Content-Type: application/json' --data-binary @- "$base/auth/login" | \
  sed -n 's/.*"accessToken":"\([A-Za-z0-9_.-]*\)".*/\1/p')
[[ -n "$token" ]] || { echo 'Simulator bootstrap login failed' >&2; exit 1; }
post() {
  curl -fsS -H "Authorization: Bearer $token" -H 'Content-Type: application/json' -d "$2" "$base$1" |
    grep -q '"code":0'
}
post /api/v1/lab/client/register '{"expires":3600}'
sleep 2
post /api/v1/lab/client/catalog/push '{"channelCount":1,"catalogName":"FFmpeg-"}'
echo 'FFmpeg 模拟设备已注册；打开设备列表，选择 FFmpeg-1 通道。'
