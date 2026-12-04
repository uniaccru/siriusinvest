#!/bin/sh
# Один шаблон конфигурации на оба узла: отличия (имя, адреса) приходят из переменных окружения.
# Контейнер работает от пользователя postgres (см. Dockerfile), root и gosu не нужны.
set -e

envsubst '${PATRONI_SCOPE} ${PATRONI_NAME} ${HOST_IP} ${PG_PORT} ${PATRONI_API_PORT} ${ETCD_HOSTS} ${POSTGRES_PASSWORD} ${REPLICATION_PASSWORD} ${PATRONI_API_PASSWORD} ${DB_ALLOWED_CIDR}' \
  < /etc/patroni/patroni.yml.tpl > /etc/patroni/patroni.yml
chmod 600 /etc/patroni/patroni.yml

exec /opt/patroni/bin/patroni /etc/patroni/patroni.yml
