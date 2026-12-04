#!/usr/bin/env bash
# Выполняется на хосте ЦОД по SSH (см. .github/workflows/deploy.yml).
# Скользящее обновление приложения: по одному экземпляру, с проверкой здоровья и откатом.
# Аргументы: <dc1|dc2> <версия без v> <образ без тега> <каталог репозитория на хосте>
set -euo pipefail

DC=$1; VERSION=$2; IMAGE=$3; REPO_DIR=$4

cd "$REPO_DIR"
git fetch --tags --quiet
git checkout --quiet "v${VERSION}"
cd infra/dc

COMPOSE=(docker compose --env-file ".env.${DC}" -p "$DC")
PREV=$(cat .last_app_image 2>/dev/null || true)
NEW="${IMAGE}:${VERSION}"

wait_healthy() { # wait_healthy <сервис>
  local cid status
  for _ in $(seq 1 60); do
    cid=$("${COMPOSE[@]}" ps -q "$1")
    status=$(docker inspect --format '{{if .State.Health}}{{.State.Health.Status}}{{else}}none{{end}}' "$cid" 2>/dev/null || echo none)
    [ "$status" = healthy ] && return 0
    sleep 3
  done
  return 1
}

rollback() {
  echo "Откат на ${PREV:-<нет предыдущего образа>}" >&2
  if [ -n "$PREV" ]; then
    APP_IMAGE="$PREV" "${COMPOSE[@]}" up -d --no-build app1 app2
  fi
}

export APP_IMAGE="$NEW"
"${COMPOSE[@]}" pull app1 app2

for svc in app1 app2; do
  echo "Обновление ${svc} -> ${NEW}"
  "${COMPOSE[@]}" up -d --no-build "$svc"
  if ! wait_healthy "$svc"; then
    echo "Экземпляр ${svc} не стал healthy за 180 с" >&2
    rollback
    exit 1
  fi
done

echo "$NEW" > .last_app_image
echo "Обновление ${DC} завершено: ${NEW}"
