#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

JAR="$ROOT_DIR/target/queueforge-0.1.0-SNAPSHOT.jar"
OUT_FILE="$ROOT_DIR/benchmarks/results-codespace.txt"
API_PORT=18080
RX_PORT=18081

if [ ! -f "$JAR" ]; then
  echo "JAR not found at $JAR; run ./mvnw -B -DskipTests package first." >&2
  exit 1
fi

if [ ! -f .env ]; then
  echo ".env not found; cannot run benchmark." >&2
  exit 1
fi

set -a
source ./.env
set +a

PIDS=()
cleanup() {
  for pid in "${PIDS[@]:-}"; do
    if [ -n "$pid" ] && kill -0 "$pid" >/dev/null 2>&1; then
      kill -9 "$pid" >/dev/null 2>&1 || true
      wait "$pid" >/dev/null 2>&1 || true
    fi
  done
  docker compose down -v >/dev/null 2>&1 || true
}
trap cleanup EXIT

psql_val() {
  docker compose exec -T postgres psql -t -A -U "${DATABASE_USERNAME}" -d queueforge -c "$1" </dev/null
}

wait_http() {
  local url="$1"
  local auth="${2:-}"
  for _ in $(seq 1 90); do
    if [ -n "$auth" ]; then
      if curl -fsS -H "Authorization: Bearer $auth" "$url" >/dev/null 2>&1; then return 0; fi
    else
      if curl -fsS "$url" >/dev/null 2>&1; then return 0; fi
    fi
    sleep 0.5
  done
  echo "Timed out waiting for $url" >&2
  exit 1
}

wait_delivered() {
  local target="$1"
  for _ in $(seq 1 600); do
    local cnt
    cnt=$(psql_val "SELECT count(*) FROM deliveries WHERE status = 'DELIVERED';" | tr -d '[:space:]')
    if [ "$cnt" -eq "$target" ]; then return 0; fi
    sleep 0.05
  done
  echo "Timed out waiting for $target DELIVERED rows" >&2
  exit 1
}

stop_pids() {
  local -a list=("$@")
  for pid in "${list[@]}"; do
    if kill -0 "$pid" >/dev/null 2>&1; then
      kill "$pid" >/dev/null 2>&1 || true
      wait "$pid" >/dev/null 2>&1 || true
    fi
  done
}

{
  echo "=== QUEUEFORGE STAGE 2 BENCHMARK RESULTS ==="
  echo "timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "git_commit=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
  echo "harness=QueueForgeBenchmark.java (standalone Java 21 HttpClient; k6 not installed)"
  echo ""
  echo "=== HARDWARE & SOFTWARE ENVIRONMENT ==="
  uname -a
  echo "vcpus=$(nproc)"
  lscpu | grep -E 'Model name|CPU\(s\)|Thread\(s\) per core|Core\(s\) per socket' || true
  free -h
  df -h /workspaces || df -h .
  java -version 2>&1 | head -n 3
  docker version --format 'docker_server={{.Server.Version}} api={{.Server.APIVersion}}' 2>&1 || true
  echo ""
} > "$OUT_FILE"

echo "Starting PostgreSQL 16 via Docker Compose..."
docker compose up -d postgres
for _ in $(seq 1 60); do
  if docker compose exec -T postgres pg_isready -U "${DATABASE_USERNAME}" -d queueforge </dev/null >/dev/null 2>&1; then
    break
  fi
  sleep 0.5
done
PG_VER=$(psql_val "SHOW server_version;")
echo "postgres_version=$PG_VER" >> "$OUT_FILE"
echo "" >> "$OUT_FILE"

echo "Creating benchmark API key via CLI..."
export QUEUEFORGE_BENCH_API_KEY
QUEUEFORGE_BENCH_API_KEY=$(java -jar "$JAR" --app.cli=create-api-key --app.key-name=bench-tenant)

echo "Starting API JVM (worker disabled) and Demo Receiver JVM..."
java -Xmx512m -jar "$JAR" --app.role=api --spring.profiles.active=dev --server.port="$API_PORT" >/tmp/bench_api.log 2>&1 &
API_PID=$!
PIDS+=("$API_PID")

java -Xmx256m -jar "$JAR" --app.role=receiver --spring.profiles.active=dev --server.port="$RX_PORT" >/tmp/bench_rx.log 2>&1 &
RX_PID=$!
PIDS+=("$RX_PID")

wait_http "http://127.0.0.1:${API_PORT}/api/v1/endpoints" "$QUEUEFORGE_BENCH_API_KEY"
wait_http "http://127.0.0.1:${RX_PORT}/receiver/status"

EP_JSON=$(curl -fsS -X POST "http://127.0.0.1:${API_PORT}/api/v1/endpoints" \
  -H "Authorization: Bearer ${QUEUEFORGE_BENCH_API_KEY}" \
  -H "Content-Type: application/json" \
  -d "{\"url\":\"http://127.0.0.1:${RX_PORT}/receiver/webhook\",\"description\":\"bench-rx\",\"event_types\":[\"bench.order\"]}")
EP_SECRET=$(printf '%s' "$EP_JSON" | python3 -c 'import sys; import re; s=sys.stdin.read(); m=re.search(r"\"secret\":\"([^\"]+)\"", s); print(m.group(1) if m else "")')
if [ -z "$EP_SECRET" ]; then
  echo "Failed to extract endpoint secret" >&2
  exit 1
fi

curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/mode" \
  -H "Content-Type: application/json" \
  -d "{\"mode\":\"SUCCEED\",\"signing_secret\":\"${EP_SECRET}\"}" >/dev/null

# Compile benchmark class once for crisp startup
TMP_CLS=$(mktemp -d)
javac -d "$TMP_CLS" "$ROOT_DIR/benchmarks/QueueForgeBenchmark.java"

echo "=== A. INGESTION RPS & LATENCY (16 concurrent clients, 1 subscribed endpoint, worker off) ===" | tee -a "$OUT_FILE"
java -cp "$TMP_CLS" QueueForgeBenchmark distinct "http://127.0.0.1:${API_PORT}/api/v1/events" 200 16 "warmup" >/dev/null
psql_val "TRUNCATE delivery_attempts, deliveries, events, idempotency_keys CASCADE;" >/dev/null

java -cp "$TMP_CLS" QueueForgeBenchmark distinct "http://127.0.0.1:${API_PORT}/api/v1/events" 2000 16 "dist" | tee -a "$OUT_FILE"
echo "distinct_db_events=$(psql_val 'SELECT count(*) FROM events;') distinct_db_deliveries=$(psql_val 'SELECT count(*) FROM deliveries;')" | tee -a "$OUT_FILE"

psql_val "TRUNCATE delivery_attempts, deliveries, events, idempotency_keys CASCADE;" >/dev/null
java -cp "$TMP_CLS" QueueForgeBenchmark duplicate "http://127.0.0.1:${API_PORT}/api/v1/events" 1000 16 "hot-dup" | tee -a "$OUT_FILE"
echo "duplicate_db_events=$(psql_val 'SELECT count(*) FROM events;') duplicate_db_deliveries=$(psql_val 'SELECT count(*) FROM deliveries;') stuck_idem_rows=$(psql_val 'SELECT count(*) FROM idempotency_keys WHERE response_status = 0;')" | tee -a "$OUT_FILE"
echo "" | tee -a "$OUT_FILE"

echo "=== B. WORKER DELIVERY THROUGHPUT (1000 events, HMAC-verified loopback HTTP, concurrency=8 per worker JVM, pre-booted gate) ===" | tee -a "$OUT_FILE"
run_worker_bench() {
  local workers="$1"
  local label="$2"
  local events=1000

  psql_val "TRUNCATE delivery_attempts, deliveries, events, idempotency_keys CASCADE;" >/dev/null
  psql_val "UPDATE endpoints SET circuit_state='CLOSED', consecutive_failures=0, circuit_open_count=0, circuit_open_until=NULL, circuit_deferrals=0;" >/dev/null
  curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/reset" >/dev/null
  curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/mode" -H "Content-Type: application/json" -d "{\"mode\":\"SUCCEED\",\"signing_secret\":\"${EP_SECRET}\"}" >/dev/null
  java -cp "$TMP_CLS" QueueForgeBenchmark distinct "http://127.0.0.1:${API_PORT}/api/v1/events" "$events" 16 "$label" >/dev/null
  # Hold deliveries in the future so all worker JVMs finish booting before timing starts.
  psql_val "UPDATE deliveries SET next_attempt_at = now() + interval '10 minutes';" >/dev/null

  local -a wpids=()
  for i in $(seq 1 "$workers"); do
    java -Xmx256m -jar "$JAR" --app.role=worker --spring.profiles.active=dev --app.worker.concurrency=8 --app.worker.poll-interval-ms=50 >"/tmp/bench_${label}_${i}.log" 2>&1 &
    local wp=$!
    wpids+=("$wp")
    PIDS+=("$wp")
  done
  for i in $(seq 1 "$workers"); do
    for _ in $(seq 1 150); do
      if grep -q 'Worker engine started' "/tmp/bench_${label}_${i}.log" 2>/dev/null; then break; fi
      sleep 0.1
    done
  done

  local t0 t1 elapsed rx wps
  t0=$(date +%s%3N)
  psql_val "UPDATE deliveries SET next_attempt_at = now();" >/dev/null
  wait_delivered "$events"
  t1=$(date +%s%3N)
  elapsed=$((t1 - t0))
  stop_pids "${wpids[@]}"

  rx=$(curl -fsS "http://127.0.0.1:${RX_PORT}/receiver/status" | python3 -c 'import sys,re; s=sys.stdin.read(); print("unique=" + re.search(r"\"unique_events\":(\d+)",s).group(1), "total_http=" + re.search(r"\"total_requests\":(\d+)",s).group(1), "rejected=" + re.search(r"\"rejected_requests\":(\d+)",s).group(1))')
  wps=$(awk -v n="$events" -v ms="$elapsed" 'BEGIN { printf "%.2f", n / (ms / 1000.0) }')
  echo "workers=${workers} events=${events} elapsed_ms=${elapsed} deliveries_per_sec=${wps} ${rx}" | tee -a "$OUT_FILE"
}

run_worker_bench 1 "w1"
run_worker_bench 4 "w4"
echo "" | tee -a "$OUT_FILE"

echo "=== C. CIRCUIT BREAKER WASTED HTTP CALL PREVENTION (100 events, max_attempts=5, threshold=5, cooldown=60s, concurrency=1) ===" | tee -a "$OUT_FILE"
psql_val "TRUNCATE delivery_attempts, deliveries, events, idempotency_keys CASCADE;" >/dev/null
psql_val "UPDATE endpoints SET circuit_state='CLOSED', consecutive_failures=0, circuit_open_count=0, circuit_open_until=NULL, circuit_deferrals=0;" >/dev/null
curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/reset" >/dev/null
curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/mode" -H "Content-Type: application/json" -d "{\"mode\":\"FAIL\",\"signing_secret\":\"${EP_SECRET}\"}" >/dev/null
java -cp "$TMP_CLS" QueueForgeBenchmark distinct "http://127.0.0.1:${API_PORT}/api/v1/events" 100 10 "cb" >/dev/null

java -Xmx256m -jar "$JAR" --app.role=worker --spring.profiles.active=dev \
  --app.worker.concurrency=1 --app.worker.poll-interval-ms=50 \
  --app.worker.base-retry-delay-ms=50 --app.worker.max-retry-delay-ms=200 \
  --app.worker.circuit.failure-threshold=5 --app.worker.circuit.base-cooldown-ms=60000 >/tmp/bench_cb.log 2>&1 &
CB_PID=$!
PIDS+=("$CB_PID")
for _ in $(seq 1 120); do
  if [ "$(psql_val "SELECT circuit_state FROM endpoints LIMIT 1;")" = "OPEN" ]; then break; fi
  sleep 0.1
done
sleep 6
stop_pids "$CB_PID"

CB_STATE=$(psql_val "SELECT circuit_state FROM endpoints LIMIT 1;")
CB_DEFERRALS=$(psql_val "SELECT circuit_deferrals FROM endpoints LIMIT 1;")
CB_ATTEMPTS_SUM=$(psql_val "SELECT COALESCE(sum(attempt_count), 0) FROM deliveries;")
CB_HTTP=$(curl -fsS "http://127.0.0.1:${RX_PORT}/receiver/status" | python3 -c 'import sys,re; s=sys.stdin.read(); print(re.search(r"\"total_requests\":(\d+)",s).group(1))')
CB_BASELINE=500
CB_WASTED_BASELINE=495
CB_PREVENTED_PCT=$(awk -v actual="$CB_HTTP" -v base="$CB_BASELINE" 'BEGIN { printf "%.2f", (1.0 - (actual / base)) * 100.0 }')
CB_WASTED_PREVENTED_PCT=$(awk -v actual="$CB_HTTP" -v wasted="$CB_WASTED_BASELINE" 'BEGIN { extra = (actual > 5 ? actual - 5 : 0); printf "%.2f", ((wasted - extra) / wasted) * 100.0 }')

echo "circuit_state=${CB_STATE} actual_http_calls=${CB_HTTP} sum_attempt_count=${CB_ATTEMPTS_SUM} circuit_deferrals=${CB_DEFERRALS} baseline_no_cb_attempts=${CB_BASELINE} total_calls_reduced_pct=${CB_PREVENTED_PCT} wasted_calls_after_threshold_prevented_pct=${CB_WASTED_PREVENTED_PCT}" | tee -a "$OUT_FILE"

rm -rf "$TMP_CLS" /tmp/bench_*.log
echo "Saved raw results to $OUT_FILE"
