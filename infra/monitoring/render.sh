#!/usr/bin/env bash
# Генерирует prometheus/prometheus.yml из списков целей в .env
set -euo pipefail
cd "$(dirname "$0")"
set -a; . ./.env; set +a

# a:1,b:2  ->  'a:1','b:2'
q() { echo "$1" | sed "s/[^,][^,]*/'&'/g"; }

cat > prometheus/prometheus.yml <<YAML
global:
  scrape_interval: 5s
  evaluation_interval: 5s

rule_files:
  - /etc/prometheus/alerts.yml

alerting:
  alertmanagers:
    - static_configs:
        - targets: ['alertmanager:9093']

scrape_configs:
  - job_name: bank-app
    metrics_path: /actuator/prometheus
    static_configs:
      - targets: [$(q "$APP_TARGETS")]
  - job_name: patroni
    metrics_path: /metrics
    static_configs:
      - targets: [$(q "$PATRONI_TARGETS")]
  - job_name: postgres
    static_configs:
      - targets: [$(q "$EXPORTER_TARGETS")]
  - job_name: cadvisor
    static_configs:
      - targets: [$(q "$CADVISOR_TARGETS")]
  - job_name: etcd
    static_configs:
      - targets: [$(q "$ETCD_TARGETS")]
  - job_name: prometheus
    static_configs:
      - targets: ['localhost:9090']
YAML
echo "prometheus/prometheus.yml generated"
