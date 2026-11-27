#!/bin/sh
# Выполняется один раз при первой инициализации тома Postgres (суперпользователь).
# Разделение ролей:
#   bank_owner  - владелец схемы, только для миграций Liquibase
#   bank_app    - рантайм приложения (DML без DDL, без UPDATE/DELETE на журналах)
#   bank_report - только чтение (BI / сверки), приложением не используется
set -e

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "postgres" <<EOSQL
CREATE ROLE bank_owner  LOGIN PASSWORD '${BANK_OWNER_PASSWORD}';
CREATE ROLE bank_app    LOGIN PASSWORD '${BANK_APP_PASSWORD}';
CREATE ROLE bank_report LOGIN PASSWORD '${BANK_REPORT_PASSWORD}';
CREATE DATABASE bank OWNER bank_owner;
REVOKE CONNECT ON DATABASE bank FROM PUBLIC;
GRANT CONNECT ON DATABASE bank TO bank_owner, bank_app, bank_report;
EOSQL

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "bank" <<EOSQL
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT ALL ON SCHEMA public TO bank_owner;
GRANT USAGE ON SCHEMA public TO bank_app, bank_report;
EOSQL
