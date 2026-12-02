#!/usr/bin/env bash
# Проверка восстановления: берёт последний бэкап, поднимает чистый Postgres в контейнере, восстанавливает,
# проверяет инварианты ledger и печатает время восстановления (оценка RTO) и возраст копии (оценка RPO бэкапа).
set -euo pipefail
cd "$(dirname "$0")"
set -a; . ./.env; set +a

latest=$(ls -1t backups/bank-*.dump.enc 2>/dev/null | head -1 || true)
[ -n "${latest}" ] || { echo "Нет бэкапов в ./backups"; exit 1; }

mtime=$(stat -c %Y "${latest}" 2>/dev/null || stat -f %m "${latest}")
age=$(( $(date +%s) - mtime ))
echo "Бэкап: ${latest}"
echo "Возраст копии: ${age} c (RPO для сценария логической потери данных)"

if command -v sha256sum >/dev/null 2>&1; then
  (cd backups && sha256sum -c "$(basename "${latest}").sha256")
fi

name=bank-restore-test
docker rm -f "${name}" >/dev/null 2>&1 || true
trap 'docker rm -f "${name}" >/dev/null 2>&1 || true' EXIT

start=$(date +%s)
docker run -d --name "${name}" -e POSTGRES_PASSWORD=restore postgres:16-alpine >/dev/null
# официальный образ стартует дважды (временный сервер при инициализации): ждём второй старт
until [ "$(docker logs "${name}" 2>&1 | grep -c 'ready to accept connections')" -ge 2 ]; do sleep 1; done

docker exec "${name}" createdb -U postgres restored
openssl enc -d -aes-256-cbc -pbkdf2 -pass env:BACKUP_PASSPHRASE -in "${latest}" \
  | docker exec -i "${name}" pg_restore -U postgres -d restored --no-owner --no-privileges --exit-on-error
elapsed=$(( $(date +%s) - start ))

q() { docker exec "${name}" psql -U postgres -d restored -tAc "$1"; }
accounts=$(q "select count(*) from accounts")
transfers=$(q "select count(*) from transfers")
entries=$(q "select count(*) from ledger_entries")
mismatch=$(q "select count(*) from accounts a where a.balance <> coalesce((select sum(case e.direction when 'CREDIT' then e.amount else -e.amount end) from ledger_entries e where e.account_id = a.id), 0)")
total=$(q "select coalesce(sum(balance), 0) from accounts")

echo "----- результат -----"
echo "Счетов: ${accounts}, переводов: ${transfers}, проводок: ${entries}"
echo "Счетов с расхождением баланса и проводок: ${mismatch} (ожидается 0)"
echo "Сумма всех остатков: ${total} (ожидается 0.00)"
echo "Время восстановления (RTO для этого объёма данных): ${elapsed} c"

if [ "${mismatch}" != "0" ] || [ "$(echo "${total}" | tr -d ' ')" != "0.00" ]; then
  echo "ОШИБКА: инварианты нарушены"; exit 2
fi
echo "OK: восстановление успешно, инварианты соблюдены"
