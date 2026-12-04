# Общий шаблон для pg1 (ЦОД1) и pg2 (ЦОД2). Значения подставляет entrypoint.sh из окружения.
scope: ${PATRONI_SCOPE}
name: ${PATRONI_NAME}

restapi:
  listen: 0.0.0.0:8008
  connect_address: ${HOST_IP}:${PATRONI_API_PORT}
  # защищает опасные операции (switchover, failover, restart); GET /metrics и /health остаются открытыми
  authentication:
    username: patroni
    password: ${PATRONI_API_PASSWORD}

etcd3:
  hosts: ${ETCD_HOSTS}

bootstrap:
  dcs:
    ttl: 30
    loop_wait: 10
    retry_timeout: 10
    maximum_lag_on_failover: 1048576
    # RPO = 0: повышать можно только синхронную реплику; без неё primary не подтверждает записи
    synchronous_mode: true
    synchronous_mode_strict: true
    postgresql:
      use_pg_rewind: true
      use_slots: true
      parameters:
        wal_level: replica
        hot_standby: "on"
        max_wal_senders: 10
        max_replication_slots: 10
        wal_log_hints: "on"
        max_connections: 200
        password_encryption: scram-sha-256
  initdb:
    - encoding: UTF8
    - data-checksums
  pg_hba:
    - host replication replicator ${DB_ALLOWED_CIDR} scram-sha-256
    - host all all ${DB_ALLOWED_CIDR} scram-sha-256
  # создание ролей и базы (заменяет docker/postgres/init-roles.sh)
  post_init: /scripts/post_init.sh

postgresql:
  listen: 0.0.0.0:5432
  connect_address: ${HOST_IP}:${PG_PORT}
  data_dir: /var/lib/postgresql/data/pgdata
  bin_dir: /usr/lib/postgresql/16/bin
  authentication:
    superuser:
      username: postgres
      password: ${POSTGRES_PASSWORD}
    replication:
      username: replicator
      password: ${REPLICATION_PASSWORD}

tags:
  nofailover: false
  noloadbalance: false
  clonefrom: false
  nosync: false
