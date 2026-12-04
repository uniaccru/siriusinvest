#!/usr/bin/env bash
# Сквозная проверка работающего стека (профиль dev): бизнес-сценарий и негативные проверки безопасности.
# Переменные: BASE (по умолчанию http://localhost:8080), COMPOSE (команда compose для чтения логов),
#             ML_BASE (если задан, проверяется интеграция с антифрод-сервисом).
set -euo pipefail

BASE=${BASE:-http://localhost:8080}
COMPOSE=${COMPOSE:-docker compose}
ML_BASE=${ML_BASE:-}
FROM=40817810000000000001   # счёт alice
TO=40817810000000000003     # счёт bob
ALICE_SECRET=alice-dev-hmac-secret

pass() { echo "ok:   $*"; }
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { # expect <описание> <ожидаемое> <фактическое>
  [ "$2" = "$3" ] && pass "$1" || fail "$1: ожидалось '$2', получено '$3'"
}

TMP=$(mktemp)
trap 'rm -f "$TMP"' EXIT
RESP_CODE=""; RESP_BODY=""

http() { # http <curl-аргументы...>  -> RESP_CODE, RESP_BODY
  RESP_CODE=$(curl -sS -o "$TMP" -w '%{http_code}' "$@")
  RESP_BODY=$(cat "$TMP")
}

login() { # login <user> <password> -> токен
  curl -fsS -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' \
    -d "{\"username\":\"$1\",\"password\":\"$2\"}" | jq -r .accessToken
}

LAST_TS=""; LAST_NONCE=""; LAST_SIG=""
sign() { # sign <ts> <nonce> <path> <тело> <секрет>
  local bh
  bh=$(printf '%s' "$4" | openssl dgst -sha256 -hex | awk '{print $NF}')
  printf '%s\n%s\n%s\n%s\n%s' "$1" "$2" POST "$3" "$bh" | openssl dgst -sha256 -hmac "$5" -hex | awk '{print $NF}'
}

signed_post() { # signed_post <путь> <тело> <секрет> <токен> [доп. заголовки curl...]
  local path=$1 body=$2 secret=$3 token=$4; shift 4
  LAST_TS=$(date +%s); LAST_NONCE=$(openssl rand -hex 16)
  LAST_SIG=$(sign "$LAST_TS" "$LAST_NONCE" "$path" "$body" "$secret")
  http -X POST "$BASE$path" -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
    -H "X-Timestamp: $LAST_TS" -H "X-Nonce: $LAST_NONCE" -H "X-Signature: $LAST_SIG" "$@" -d "$body"
}

replay_last() { # повтор запроса с теми же timestamp, nonce и подписью
  local path=$1 body=$2 token=$3; shift 3
  http -X POST "$BASE$path" -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
    -H "X-Timestamp: $LAST_TS" -H "X-Nonce: $LAST_NONCE" -H "X-Signature: $LAST_SIG" "$@" -d "$body"
}

# 1. Готовность приложения
echo "Ожидание готовности $BASE ..."
for _ in $(seq 1 90); do
  if curl -fsS "$BASE/actuator/health/readiness" >/dev/null 2>&1; then break; fi
  sleep 2
done
curl -fsS "$BASE/actuator/health/readiness" >/dev/null || fail "приложение не стало готово за 180 с"
pass "приложение готово"

# 2. Аутентификация
ALICE=$(login alice 'Passw0rd!'); BOB=$(login bob 'Passw0rd!'); ADMIN=$(login admin 'Admin123!')
[ -n "$ALICE" ] && [ "$ALICE" != null ] || fail "не удалось войти как alice"
pass "вход alice, bob, admin"

http -X POST "$BASE/api/auth/login" -H 'Content-Type: application/json' -d '{"username":"alice","password":"wrong-password"}'
expect "неверный пароль отклонён" 401 "$RESP_CODE"

http "$BASE/api/accounts"
expect "доступ без токена запрещён" 401 "$RESP_CODE"

http "$BASE/api/accounts" -H "Authorization: Bearer $ALICE"
expect "alice видит свои счета" 200 "$RESP_CODE"
expect "у alice два счёта" 2 "$(echo "$RESP_BODY" | jq length)"

# 3. Перевод: успешный сценарий и идемпотентность
KEY=$(openssl rand -hex 16)
BODY="{\"fromAccount\":\"$FROM\",\"toAccount\":\"$TO\",\"amount\":1500.00}"
signed_post /api/transfers "$BODY" "$ALICE_SECRET" "$ALICE" -H "Idempotency-Key: $KEY"
expect "создание перевода" 201 "$RESP_CODE"
expect "перевод проведён" COMPLETED "$(echo "$RESP_BODY" | jq -r .status)"
TRANSFER_ID=$(echo "$RESP_BODY" | jq -r .id)
FIRST_TS=$LAST_TS; FIRST_NONCE=$LAST_NONCE; FIRST_SIG=$LAST_SIG

# 3a. Повтор перехваченного запроса (те же заголовки подписи) должен быть отклонён
LAST_TS=$FIRST_TS; LAST_NONCE=$FIRST_NONCE; LAST_SIG=$FIRST_SIG
replay_last /api/transfers "$BODY" "$ALICE" -H "Idempotency-Key: $KEY"
expect "replay подписанного запроса отклонён" 401 "$RESP_CODE"

# 3b. Новый валидный запрос с тем же Idempotency-Key возвращает тот же перевод и не списывает деньги второй раз
signed_post /api/transfers "$BODY" "$ALICE_SECRET" "$ALICE" -H "Idempotency-Key: $KEY"
expect "идемпотентный повтор" 200 "$RESP_CODE"
expect "тот же перевод" "$TRANSFER_ID" "$(echo "$RESP_BODY" | jq -r .id)"

# 3c. Тот же ключ с другим телом
OTHER="{\"fromAccount\":\"$FROM\",\"toAccount\":\"$TO\",\"amount\":1.00}"
signed_post /api/transfers "$OTHER" "$ALICE_SECRET" "$ALICE" -H "Idempotency-Key: $KEY"
expect "повторное использование ключа с другим телом" 422 "$RESP_CODE"

# 4. Подпись запроса
http -X POST "$BASE/api/transfers" -H "Authorization: Bearer $ALICE" -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $(openssl rand -hex 16)" -d "$BODY"
expect "запрос без подписи отклонён" 401 "$RESP_CODE"

TS=$(date +%s); NONCE=$(openssl rand -hex 16)
SIG=$(sign "$TS" "$NONCE" /api/transfers "$BODY" "$ALICE_SECRET")
http -X POST "$BASE/api/transfers" -H "Authorization: Bearer $ALICE" -H 'Content-Type: application/json' \
  -H "X-Timestamp: $TS" -H "X-Nonce: $NONCE" -H "X-Signature: $SIG" -H "Idempotency-Key: $(openssl rand -hex 16)" \
  -d "{\"fromAccount\":\"$FROM\",\"toAccount\":\"$TO\",\"amount\":9999.00}"
expect "подмена тела запроса (подпись не совпала) отклонена" 401 "$RESP_CODE"

# 5. Изоляция данных и права
http "$BASE/api/accounts/$FROM" -H "Authorization: Bearer $BOB"
expect "bob не видит счёт alice (IDOR)" 404 "$RESP_CODE"

http "$BASE/api/transfers/$TRANSFER_ID" -H "Authorization: Bearer $BOB"
expect "bob не видит перевод alice" 404 "$RESP_CODE"

http "$BASE/api/admin/audit/verify" -H "Authorization: Bearer $ALICE"
expect "обычному пользователю закрыт админский эндпоинт" 403 "$RESP_CODE"

# 6. Остаток получателя изменился ровно на сумму перевода
http "$BASE/api/accounts/$TO" -H "Authorization: Bearer $BOB"
expect "остаток bob" true "$(echo "$RESP_BODY" | jq '.balance == 501500')"

# 7. Крупный перевод: подтверждение по OTP
BIG="{\"fromAccount\":\"$FROM\",\"toAccount\":\"$TO\",\"amount\":150000.00}"
signed_post /api/transfers "$BIG" "$ALICE_SECRET" "$ALICE" -H "Idempotency-Key: $(openssl rand -hex 16)"
expect "крупный перевод создан" 201 "$RESP_CODE"
expect "крупный перевод ждёт подтверждения" CHALLENGED "$(echo "$RESP_BODY" | jq -r .status)"
BIG_ID=$(echo "$RESP_BODY" | jq -r .id)

sleep 1
OTP=$($COMPOSE logs --no-color app 2>/dev/null | grep "MOCK OTP" | grep "$BIG_ID" | tail -1 | sed -E 's/.*code=([0-9]{6}).*/\1/')
[ -n "$OTP" ] || fail "OTP не найден в логах приложения"

WRONG=$([ "$OTP" = 000000 ] && echo 111111 || echo 000000)
signed_post "/api/transfers/$BIG_ID/confirm" "{\"otp\":\"$WRONG\"}" "$ALICE_SECRET" "$ALICE"
expect "неверный OTP отклонён" 422 "$RESP_CODE"

signed_post "/api/transfers/$BIG_ID/confirm" "{\"otp\":\"$OTP\"}" "$ALICE_SECRET" "$ALICE"
expect "подтверждение верным OTP" 200 "$RESP_CODE"
expect "крупный перевод проведён после подтверждения" COMPLETED "$(echo "$RESP_BODY" | jq -r .status)"

# 8. Журнал аудита: хэш-цепочка цела
sleep 3
http "$BASE/api/admin/audit/verify" -H "Authorization: Bearer $ADMIN"
expect "проверка журнала аудита доступна админу" 200 "$RESP_CODE"
expect "хэш-цепочка аудита цела" true "$(echo "$RESP_BODY" | jq '.valid == true and .checked > 0')"

# 9. Метрики для мониторинга
http "$BASE/actuator/prometheus"
expect "метрики Prometheus отдаются" 200 "$RESP_CODE"
grep -q "http_server_requests" <<<"$RESP_BODY" || fail "в метриках нет http_server_requests"
pass "метрики содержат http_server_requests"

# 10. Интеграция с антифрод-сервисом (если включена)
if [ -n "$ML_BASE" ]; then
  curl -fsS "$ML_BASE/ready" >/dev/null || fail "антифрод-сервис не готов"
  pass "антифрод-сервис готов"
  APP_LOGS=$($COMPOSE logs --no-color app 2>/dev/null || true)
  grep -q "ML_SCORING" <<<"$APP_LOGS" || fail "в логах приложения нет ML_SCORING (скоринг не вызывался)"
  pass "приложение получает скоринг от модели"
fi

echo "Все проверки пройдены."
