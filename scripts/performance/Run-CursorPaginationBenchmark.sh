#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

POSTGRES_IMAGE="${POSTGRES_IMAGE:-postgres:15-alpine}"
BENCH_PORT="${BENCH_PORT:-55439}"
ROWS="${1:-${ROWS:-100000}}"
REPEATS="${2:-${REPEATS:-30}}"
OUTPUT_DIR="${3:-${OUTPUT_DIR:-docs/performance/cursor}}"

PG_JAR="${PG_JAR:-$(find "${HOME}/.m2/repository/org/postgresql/postgresql" -name 'postgresql-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | sort -V | tail -n 1)}"
if [[ -z "$PG_JAR" || ! -f "$PG_JAR" ]]; then
  echo "PostgreSQL JDBC jar not found under ~/.m2/repository/org/postgresql/postgresql. Run ./mvnw test-compile first or set PG_JAR." >&2
  exit 1
fi

export BENCHMARK_DB_USER="${BENCHMARK_DB_USER:-benchmark}"
if [[ -z "${BENCHMARK_DB_PASSWORD:-}" ]]; then
  if command -v openssl >/dev/null 2>&1; then
    BENCHMARK_DB_PASSWORD="$(openssl rand -hex 12)"
  else
    BENCHMARK_DB_PASSWORD="bench-$$-$(date +%s)"
  fi
  export BENCHMARK_DB_PASSWORD
fi

CONTAINER_NAME="diagramio-cursor-bench-$$"
cleanup() {
  docker rm -f "$CONTAINER_NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "Starting temporary PostgreSQL $POSTGRES_IMAGE on 127.0.0.1:${BENCH_PORT}..."
docker run -d --rm \
  --name "$CONTAINER_NAME" \
  -e "POSTGRES_USER=${BENCHMARK_DB_USER}" \
  -e "POSTGRES_PASSWORD=${BENCHMARK_DB_PASSWORD}" \
  -e "POSTGRES_DB=postgres" \
  -p "127.0.0.1:${BENCH_PORT}:5432" \
  "$POSTGRES_IMAGE" >/dev/null

for _ in $(seq 1 30); do
  if docker exec "$CONTAINER_NAME" pg_isready -U "$BENCHMARK_DB_USER" -d postgres >/dev/null 2>&1; then
    break
  fi
  sleep 1
done

if ! docker exec "$CONTAINER_NAME" pg_isready -U "$BENCHMARK_DB_USER" -d postgres >/dev/null 2>&1; then
  echo "Temporary PostgreSQL failed to become ready in time." >&2
  exit 1
fi

echo "Running CursorPaginationBenchmark - rows=$ROWS, repeats=$REPEATS, output=$OUTPUT_DIR..."
java --class-path "$PG_JAR" \
  scripts/performance/CursorPaginationBenchmark.java \
  "jdbc:postgresql://127.0.0.1:${BENCH_PORT}/postgres" \
  "$OUTPUT_DIR" \
  "$ROWS" \
  "$REPEATS"
