# Инфраструктура: 2 ЦОД, Patroni, мониторинг

Схема: ЦОД1 (VLAN 20) основной, ЦОД2 (VLAN 21) резерв, сервер мониторинга (VLAN 30) со своим стеком и третьим узлом etcd.

```
ЦОД1: etcd1, pg1 (Patroni), app1+app2, nginx+nginx2, exporter, promtail, cadvisor, autoheal
ЦОД2: etcd2, pg2 (Patroni), app1+app2, nginx+nginx2, exporter, promtail, cadvisor, autoheal
Мониторинг: etcd3, Prometheus, Alertmanager, Loki, Grafana + отдельный Postgres для Grafana
Бэкапы (отдельный хост): backup (pg_dump с реплики, шифрование), restore-test.sh
```

Один `docker-compose.yml` в `dc/` обслуживает оба ЦОД; различия в `.env.dc1` / `.env.dc2`.
Один шаблон `patroni/patroni.yml.tpl` обслуживает оба узла БД; различия приходят из переменных окружения.

## Что где настраивается

| Что | Файл |
|---|---|
| Репликация, синхронность, failover, защита от split-brain | `patroni/patroni.yml.tpl` (`synchronous_mode`, `synchronous_mode_strict`, `ttl`, `use_pg_rewind`) |
| Роли БД, права | `patroni/post_init.sh` + `src/main/resources/db/changelog/changes/002-security.sql` |
| Как приложение находит primary | `DB_HOSTS` в `.env.*` -> `spring.datasource.url` (`targetServerType=primary`) |
| Вход и резерв между ЦОД | `dc/nginx/*.template` (в ЦОД1 ЦОД2 прописан как `backup`) |
| Метрики, алерты | `monitoring/prometheus/alerts.yml`, дашборд `monitoring/grafana/dashboards` |
| Логи | `dc/promtail/promtail.yml` -> Loki |

## Запуск

Порядок важен: strict-режим синхронной репликации не даёт primary подтверждать записи, пока нет синхронной реплики,
а миграции Liquibase и сидер пишут в БД.

1. Скопировать `.env` файлы и заменить IP и пароли:
   `cp dc/.env.dc1.example dc/.env.dc1`, `cp dc/.env.dc2.example dc/.env.dc2`, `cp monitoring/.env.example monitoring/.env`
2. Мониторинг (etcd3 нужен кворуму): `cd monitoring && ./render.sh && docker compose up -d`
3. ЦОД1, только инфраструктура БД: `cd dc && docker compose --env-file .env.dc1 -p dc1 up -d --build etcd pg postgres-exporter promtail cadvisor`
4. ЦОД2, то же с `.env.dc2` и `-p dc2`. Дождаться, пока `docker exec pg1 patronictl list` покажет Leader (pg1) и Sync Standby (pg2).
5. ЦОД1, всё остальное: `docker compose --env-file .env.dc1 -p dc1 up -d --build` (подтянет приложения, nginx, autoheal)
6. ЦОД2, то же с `.env.dc2` и `-p dc2`.
7. Бэкапы (лучше на отдельном хосте): `cd backup && cp .env.example .env && docker compose up -d --build`

Проверка: `curl http://<ЦОД1>/healthz`, Grafana `http://<мониторинг>:3000` (admin / пароль из `.env`), дашборд `Bank / Bank transfer: overview`.

### Пробный запуск на одной машине
Те же файлы, один `HOST_IP` и разные порты в `.env.dc1`/`.env.dc2`/`monitoring/.env`
(например, ЦОД2: `PG_PORT=5433 PATRONI_API_PORT=8009 ETCD_CLIENT_PORT=2381 ETCD_PEER_PORT=2382 APP1_PORT=8083 APP2_PORT=8084 NGINX_PORT=8090 NGINX2_PORT=8091 EXPORTER_PORT=9188 CADVISOR_PORT=8089`,
мониторинг: `ETCD_CLIENT_PORT=2383 ETCD_PEER_PORT=2384`). Адреса в `ETCD_*`, `DB_HOSTS`, `*_TARGETS`, `PEER_UPSTREAM` должны содержать эти порты.
cAdvisor на двух стеках одновременно запускать не нужно: оставь один.

## Что реплицировано и что делает автоматика

| Компонент | Как устойчив | Автоматика |
|---|---|---|
| Приложение | 2 экземпляра в каждом ЦОД (stateless), общее состояние только в БД | `restart: unless-stopped` при падении; `autoheal` перезапускает зависший (unhealthy); nginx выводит упавший из upstream (`max_fails`) |
| Вход | 2 nginx в каждом ЦОД; в ЦОД1 ЦОД2 прописан как `backup` | WAF/балансировщик перед nginx выбирает порты `NGINX_PORT` и `NGINX2_PORT` обоих ЦОД |
| Postgres | primary + синхронная реплика в другом ЦОД | Patroni: failover, защита от split-brain |
| etcd | 3 узла (ЦОД1, ЦОД2, мониторинг), кворум 2 из 3 | отказ одного узла переносится |
| Мониторинг | один сервер | отказ не влияет на переводы (теряются метрики и алерты) |
| Бэкапы | отдельный хост, шифрование, ротация | см. ниже |

Остаётся единой точкой отказа: сервер мониторинга как третий узел etcd (при его отказе вместе с одним ЦОД кворума нет),
сам WAF/граница сети и канал между ЦОД. Это описываем как остаточные риски.

## Бэкапы и восстановление

Репликация защищает от отказа узла или ЦОД, но не от ошибочного удаления данных или логического повреждения: реплика повторит всё.
Для этого есть отдельный контур `backup/`:
- раз в `BACKUP_INTERVAL_SEC` (по умолчанию час) `pg_dump` снимается с реплики (`prefer-standby`), шифруется AES-256 (парольная фраза `BACKUP_PASSPHRASE`, хранить отдельно), рядом лежит SHA-256;
- хранится `BACKUP_KEEP` последних копий;
- роль `bank_backup` имеет только чтение данных (`pg_read_all_data`);
- `./backup/restore-test.sh` поднимает чистый Postgres, восстанавливает последнюю копию, проверяет инварианты (для каждого счёта баланс равен сумме проводок, сумма всех остатков равна нулю) и печатает время восстановления и возраст копии.

Что называем в документах:
- **RPO при отказе узла или ЦОД = 0** (синхронная реплика), при логической потере данных = интервал бэкапов (до часа).
- **RTO при отказе primary** = время failover Patroni (порядка `ttl`, около 30 с) + переподключение приложения.
- **RTO при восстановлении из бэкапа** = результат `restore-test.sh` (замерить на реальном объёме данных после нагрузочного теста).

Ограничения: копии логические, восстановление на момент снятия (без point-in-time). Для PITR нужен WAL-архив (pgBackRest).
Внешняя копия каталога `backups/` на другой носитель (правило 3-2-1) делается вручную или по расписанию, в контур не входит.
Метрики свежести бэкапов в Prometheus нет: проверять `ls -l backups` и логи контейнера `backup`.

## Демонстрация отказа
```
docker exec pg1 patronictl list                 # кто лидер
docker stop pg1                                 # отказ primary (ЦОД1)
docker stop dc1-app1-1                          # отказ экземпляра приложения: nginx уводит трафик на app2
docker exec pg2 patronictl list                 # через ~30 с pg2 стал Leader
docker start pg1                                # старый узел вернётся репликой (pg_rewind)
```
Во время нагрузки: приложение получит ошибки на время переключения (до ~30-40 с), повторы с тем же `Idempotency-Key` безопасны.
Защита от split-brain: узел, потерявший etcd, сам понижается; повышать реплику можно только синхронную.
Проверка в Grafana: алерты `NoPrimary` и `SplitBrainSuspected`.

## Что проверить руками (я не мог запустить Docker)
- Версии образов (`etcd`, `patroni`, `prometheus`, `loki`, `promtail`, `grafana`, `cadvisor`) актуальны и тег существует.
- Имена метрик Patroni и postgres_exporter в `alerts.yml` и дашборде совпадают с теми, что реально отдаются (`/metrics`, `/actuator/prometheus`, `:9187/metrics`).
- Patroni поднялся и вышел на Leader/Sync Standby; `post_init.sh` отработал (роли `bank_*` есть).
- Liquibase прошёл под `bank_owner`, приложение работает под `bank_app`.

## Остаточные риски (для документов)
- etcd без TLS и аутентификации: изолировать сетью (iptables между VLAN), в проде включить TLS.
- Patroni REST API защищён паролем только для опасных операций; порты БД и API открывать только нужным VLAN.
- Порты приложений (8081/8082) опубликованы для Prometheus: закрыть файрволом, оставив доступ только серверу мониторинга. Через nginx `/actuator` недоступен.
- При strict-режиме отказ синхронной реплики останавливает запись (осознанный выбор: целостность важнее доступности).
- Без watchdog зависший хост с живым Postgres теоретически дольше остаётся primary; для проекта это описываем как принятый риск.
- Rate limit приложения работает на экземпляр; за nginx реальный IP берётся из `X-Forwarded-For`.
