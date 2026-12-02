#!/bin/bash
# Периодический логический бэкап базы bank: pg_dump -> шифрование AES-256 -> файл + контрольная сумма.
# Снимается с реплики (prefer-standby), чтобы не нагружать primary. Хранится KEEP последних копий.
set -uo pipefail

: "${BACKUP_INTERVAL_SEC:=3600}"
: "${BACKUP_KEEP:=48}"
: "${BACKUP_PG_PORTS:=5432,5432}"
mkdir -p /backups

while true; do
  ts=$(date -u +%Y%m%dT%H%M%SZ)
  out="/backups/bank-${ts}.dump.enc"
  echo "[$(date -u +%FT%TZ)] backup start -> ${out}"

  if PGPASSWORD="${BANK_BACKUP_PASSWORD}" pg_dump \
        "host=${BACKUP_PG_HOSTS} port=${BACKUP_PG_PORTS} dbname=bank user=bank_backup connect_timeout=5 target_session_attrs=prefer-standby" \
        -Fc --no-owner \
     | openssl enc -aes-256-cbc -pbkdf2 -salt -pass env:BACKUP_PASSPHRASE -out "${out}.part"; then
    mv "${out}.part" "${out}"
    (cd /backups && sha256sum "$(basename "${out}")" > "$(basename "${out}").sha256")
    echo "[$(date -u +%FT%TZ)] backup ok: $(du -h "${out}" | cut -f1)"
    # ротация: оставляем BACKUP_KEEP последних
    ls -1t /backups/bank-*.dump.enc 2>/dev/null | tail -n +$((BACKUP_KEEP + 1)) | while read -r old; do
      rm -f "${old}" "${old}.sha256"
    done
  else
    rm -f "${out}.part"
    echo "[$(date -u +%FT%TZ)] backup FAILED" >&2
  fi
  sleep "${BACKUP_INTERVAL_SEC}"
done
