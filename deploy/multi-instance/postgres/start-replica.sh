#!/bin/sh
set -eu

PRIMARY_HOST="${POSTGRES_PRIMARY_HOST:-postgres-primary}"
PRIMARY_PORT="${POSTGRES_PRIMARY_PORT:-5432}"
REPLICATION_USER="${POSTGRES_REPLICATION_USER:-replicator}"
REPLICATION_PASSWORD="${POSTGRES_REPLICATION_PASSWORD:?POSTGRES_REPLICATION_PASSWORD must be set}"
MAX_CONNECTIONS="${POSTGRES_MAX_CONNECTIONS:-50}"

if [ ! -s "$PGDATA/PG_VERSION" ]; then
    echo "[postgres-replica] Waiting for primary ${PRIMARY_HOST}:${PRIMARY_PORT}..."
    until pg_isready -h "$PRIMARY_HOST" -p "$PRIMARY_PORT" -U "${POSTGRES_USER:-diagram}" >/dev/null 2>&1; do
        sleep 1
    done

    echo "[postgres-replica] Bootstrapping base backup from ${PRIMARY_HOST}..."
    rm -rf "${PGDATA:?}"/*
    PGPASSWORD="$REPLICATION_PASSWORD" pg_basebackup \
        -h "$PRIMARY_HOST" \
        -p "$PRIMARY_PORT" \
        -U "$REPLICATION_USER" \
        -D "$PGDATA" \
        -Fp \
        -Xs \
        -P \
        -R
    chown -R postgres:postgres "$PGDATA"
    chmod 0700 "$PGDATA"
fi

exec docker-entrypoint.sh postgres \
    -c hot_standby=on \
    -c "max_connections=${MAX_CONNECTIONS}"
