FROM postgres:16-alpine
# gosu из базового образа собран со старым Go (CVE-2025-68121), скрипт бэкапа его не использует
RUN apk add --no-cache bash openssl \
 && rm -f /usr/local/bin/gosu \
 && mkdir -p /backups && chown postgres:postgres /backups
COPY --chmod=755 backup.sh /backup.sh
USER postgres
ENTRYPOINT ["/backup.sh"]
