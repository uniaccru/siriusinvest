#!/usr/bin/env bash
# Подписанные запросы к API (dev). Требуются: curl, jq, openssl.
#   ./scripts/transfer.sh send    <fromAcc> <toAcc> <amount>
#   ./scripts/transfer.sh confirm <transferId> <otp>
#   ./scripts/transfer.sh get     <transferId>
#   ./scripts/transfer.sh balance <acc>
# Переменные: BASE, API_USER, API_PASSWORD, HMAC_SECRET (по умолчанию alice).
set -euo pipefail

BASE=${BASE:-http://localhost:8080}
API_USER=${API_USER:-alice}
API_PASSWORD=${API_PASSWORD:-Passw0rd!}
HMAC_SECRET=${HMAC_SECRET:-alice-dev-hmac-secret}

token() {
  curl -s -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$API_USER\",\"password\":\"$API_PASSWORD\"}" | jq -r .accessToken
}

# signed_post <path> <body> [extra curl args...]
signed_post() {
  local path=$1 body=$2; shift 2
  local ts nonce body_hash sig
  ts=$(date +%s)
  nonce=$(openssl rand -hex 16)
  body_hash=$(printf '%s' "$body" | openssl dgst -sha256 -hex | awk '{print $NF}')
  sig=$(printf '%s\n%s\n%s\n%s\n%s' "$ts" "$nonce" "POST" "$path" "$body_hash" \
        | openssl dgst -sha256 -hmac "$HMAC_SECRET" -hex | awk '{print $NF}')
  curl -s -i -X POST "$BASE$path" \
    -H "Authorization: Bearer $(token)" \
    -H 'Content-Type: application/json' \
    -H "X-Timestamp: $ts" -H "X-Nonce: $nonce" -H "X-Signature: $sig" \
    "$@" -d "$body"
}

case "${1:-}" in
  send)
    key=$(uuidgen 2>/dev/null || cat /proc/sys/kernel/random/uuid)
    signed_post /api/transfers \
      "{\"fromAccount\":\"$2\",\"toAccount\":\"$3\",\"amount\":$4}" \
      -H "Idempotency-Key: $key"
    ;;
  confirm)
    signed_post "/api/transfers/$2/confirm" "{\"otp\":\"$3\"}"
    ;;
  get)
    curl -s "$BASE/api/transfers/$2" -H "Authorization: Bearer $(token)" | jq .
    ;;
  balance)
    curl -s "$BASE/api/accounts/$2" -H "Authorization: Bearer $(token)" | jq .
    ;;
  *)
    sed -n '2,8p' "$0"; exit 1 ;;
esac
