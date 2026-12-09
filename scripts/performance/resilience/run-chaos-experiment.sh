#!/usr/bin/env bash
set -euo pipefail

# Experiment 4 runner:
#   ./run-chaos-experiment.sh flood   -> Flood /api/v1/auth/login alongside diagram reads
#   ./run-chaos-experiment.sh chaos   -> Read traffic while stopping and restarting a dependency container

MODE="${1:-flood}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="${COMPOSE_FILE:-$SCRIPT_DIR/../../../deploy/multi-instance/compose.yml}"
TARGET_HOST="${TARGET_HOST:-http://127.0.0.1:8088}"
USERS="${USERS:-40}"
SPAWN_RATE="${SPAWN_RATE:-10}"
RUN_TIME="${RUN_TIME:-90s}"
OUT_DIR="${OUT_DIR:-$SCRIPT_DIR/results}"

CHAOS_SERVICE="${CHAOS_SERVICE:-postgres-replica}"
CHAOS_WARMUP_SECONDS="${CHAOS_WARMUP_SECONDS:-20}"
CHAOS_DOWN_SECONDS="${CHAOS_DOWN_SECONDS:-25}"

mkdir -p "$OUT_DIR"

if ! command -v locust >/dev/null 2>&1; then
  echo "Error: locust is not installed. Install with: pip install locust" >&2
  exit 1
fi

case "$MODE" in
  flood)
    echo "[Experiment 4 - Flood] Host=$TARGET_HOST Users=$USERS SpawnRate=$SPAWN_RATE Duration=$RUN_TIME"
    locust -f "$SCRIPT_DIR/locustfile.py" \
      --headless \
      --host "$TARGET_HOST" \
      -u "$USERS" \
      -r "$SPAWN_RATE" \
      -t "$RUN_TIME" \
      --csv "$OUT_DIR/flood" \
      --only-summary
    echo "Saved CSV reports under $OUT_DIR/flood_*.csv"
    ;;

  chaos)
    echo "[Experiment 4 - Chaos] Host=$TARGET_HOST Service=$CHAOS_SERVICE Down=${CHAOS_DOWN_SECONDS}s"
    locust -f "$SCRIPT_DIR/locustfile.py" \
      --headless \
      --host "$TARGET_HOST" \
      -u "$USERS" \
      -r "$SPAWN_RATE" \
      -t "$RUN_TIME" \
      --csv "$OUT_DIR/chaos" \
      --only-summary \
      DiagramReadUser &
    LOCUST_PID=$!

    cleanup() {
      docker compose -f "$COMPOSE_FILE" start "$CHAOS_SERVICE" >/dev/null 2>&1 || true
      kill "$LOCUST_PID" >/dev/null 2>&1 || true
    }
    trap cleanup EXIT INT TERM

    echo "Phase 1 - CLOSED: warming up for ${CHAOS_WARMUP_SECONDS}s..."
    sleep "$CHAOS_WARMUP_SECONDS"

    echo "Phase 2 - OPEN: stopping container '$CHAOS_SERVICE' for ${CHAOS_DOWN_SECONDS}s..."
    docker compose -f "$COMPOSE_FILE" stop "$CHAOS_SERVICE"
    sleep "$CHAOS_DOWN_SECONDS"

    echo "Phase 3 - HALF_OPEN -> CLOSED: restarting container '$CHAOS_SERVICE'..."
    docker compose -f "$COMPOSE_FILE" start "$CHAOS_SERVICE"

    wait "$LOCUST_PID"
    trap - EXIT INT TERM
    echo "Saved CSV reports under $OUT_DIR/chaos_*.csv"
    echo "Check Grafana dashboard at http://127.0.0.1:3001 for CLOSED -> OPEN -> HALF_OPEN -> CLOSED transition."
    ;;

  *)
    echo "Usage: $0 {flood|chaos}" >&2
    exit 1
    ;;
esac
