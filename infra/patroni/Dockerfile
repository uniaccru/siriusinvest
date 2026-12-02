FROM postgres:16

RUN apt-get update \
 && apt-get install -y --no-install-recommends python3 python3-venv curl gettext-base \
 && python3 -m venv /opt/patroni \
 && /opt/patroni/bin/pip install --no-cache-dir "patroni[etcd3]" psycopg2-binary \
 && ln -s /opt/patroni/bin/patroni /usr/local/bin/patroni \
 && ln -s /opt/patroni/bin/patronictl /usr/local/bin/patronictl \
 && rm -rf /var/lib/apt/lists/*

COPY patroni.yml.tpl /etc/patroni/patroni.yml.tpl
COPY entrypoint.sh /entrypoint.sh
COPY post_init.sh /scripts/post_init.sh
RUN chmod +x /entrypoint.sh /scripts/post_init.sh

ENV PATRONICTL_CONFIG_FILE=/etc/patroni/patroni.yml
EXPOSE 5432 8008
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=6 \
  CMD curl -fsS http://localhost:8008/health || exit 1
ENTRYPOINT ["/entrypoint.sh"]
