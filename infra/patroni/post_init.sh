#!/bin/sh
# Выполняется Patroni один раз при инициализации кластера на primary. $1 = строка подключения суперпользователя.
# Роли реплицируются на standby автоматически.
set -e

psql "$1" -v ON_ERROR_STOP=1 <<EOSQL
CREATE ROLE bank_owner   LOGIN PASSWORD '${BANK_OWNER_PASSWORD}';
CREATE ROLE bank_app     LOGIN PASSWORD '${BANK_APP_PASSWORD}';
CREATE ROLE bank_report  LOGIN PASSWORD '${BANK_REPORT_PASSWORD}';
CREATE ROLE bank_monitor LOGIN PASSWORD '${MONITOR_PASSWORD}' IN ROLE pg_monitor;
CREATE ROLE bank_backup  LOGIN PASSWORD '${BANK_BACKUP_PASSWORD}' IN ROLE pg_read_all_data;
CREATE DATABASE bank OWNER bank_owner;
REVOKE CONNECT ON DATABASE bank FROM PUBLIC;
GRANT CONNECT ON DATABASE bank TO bank_owner, bank_app, bank_report, bank_backup;
\connect bank
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT ALL ON SCHEMA public TO bank_owner;
GRANT USAGE ON SCHEMA public TO bank_app, bank_report;
EOSQL
