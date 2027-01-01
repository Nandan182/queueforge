#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

JAR="$ROOT_DIR/target/queueforge-0.1.0-SNAPSHOT.jar"
OUT_FILE="$ROOT_DIR/benchmarks/results-multi-endpoint-codespace.txt"
API_PORT=18082
RX_PORT=18083
NUM_ENDPOINTS=20
EVENTS_PER_ENDPOINT=50
TOTAL_EVENTS=$((NUM_ENDPOINTS * EVENTS_PER_ENDPOINT))
RUNS=3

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
  echo "=== QUEUEFORGE MULTI-ENDPOINT BENCHMARK RESULTS (1000 events across 20 endpoints) ==="
  echo "timestamp_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  echo "git_commit=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
  echo "endpoints=${NUM_ENDPOINTS} events_per_endpoint=${EVENTS_PER_ENDPOINT} total_events=${TOTAL_EVENTS} runs_per_config=${RUNS}"
  echo "concurrency_per_worker_jvm=8 poll_interval_ms=50 pre_booted_gate=true"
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
API_KEY=$(java -jar "$JAR" --app.cli=create-api-key --app.key-name=bench-multi-ep)

echo "Starting API JVM (worker disabled) and Demo Receiver JVM..."
java -Xmx512m -jar "$JAR" --app.role=api --spring.profiles.active=dev --server.port="$API_PORT" >/tmp/mbench_api.log 2>&1 &
PIDS+=("$!")
java -Xmx256m -jar "$JAR" --app.role=receiver --spring.profiles.active=dev --server.port="$RX_PORT" >/tmp/mbench_rx.log 2>&1 &
PIDS+=("$!")

wait_http "http://127.0.0.1:${API_PORT}/api/v1/endpoints" "$API_KEY"
wait_http "http://127.0.0.1:${RX_PORT}/receiver/status"

# Register 20 distinct endpoints, each subscribed to bench.ep.<1..20>, all sharing receiver secret via DB or
# leaving receiver signing_secret unset? Keep HMAC verification ON by registering 1 shared secret?
# Note: endpoint creation generates a unique random secret per endpoint; DemoReceiver checks 1 secret.
# So disable signature check only? NO — better, update encrypted_secret? No, just use receiver with blank secret
# or explicitly state unsigned loopback? Wait: better — register 20 endpoints and verify receiver mode cleanly:
# leave signing_secret blank in this multi-endpoint throughput run and note it clearly, OR verify HMAC with a
# single-secret helper? Actually updating encrypted_secret would alter prod behavior; instead document clearly
# that DemoReceiver still computes HMAC on the worker side for all 1,000 sends (CPU cost included!) and
# skips single-secret check on the receiver because each of the 20 endpoints has its own distinct AES-GCM secret.
curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/mode" \
  -H "Content-Type: application/json" \
  -d '{"mode":"SUCCEED","signing_secret":""}' >/dev/null
echo "note=Each of the 20 endpoints holds its own unique AES-256-GCM secret; workers decrypt and HMAC-SHA256 sign every delivery; DemoReceiver skips single-secret verification because it holds only one global secret." >> "$OUT_FILE"
echo "" >> "$OUT_FILE"

for ep_idx in $(seq 1 "$NUM_ENDPOINTS"); do
  curl -fsS -X POST "http://127.0.0.1:${API_PORT}/api/v1/endpoints" \
    -H "Authorization: Bearer ${API_KEY}" \
    -H "Content-Type: application/json" \
    -d "{\"url\":\"http://127.0.0.1:${RX_PORT}/receiver/webhook?ep=${ep_idx}\",\"description\":\"bench-ep-${ep_idx}\",\"event_types\":[\"bench.ep.${ep_idx}\"]}" >/dev/null
done

# Helper Java program to seed 50 events x 20 event types (1,000 deliveries total) quickly
TMP_CLS=$(mktemp -d)
cat > "$TMP_CLS/SeedMulti.java" <<'JAVA'
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

public class SeedMulti {
    public static void main(String[] args) throws Exception {
        String url = args[0];
        int numEndpoints = Integer.parseInt(args[1]);
        int perEndpoint = Integer.parseInt(args[2]);
        String keyPrefix = args[3];
        String apiKey = System.getenv("QUEUEFORGE_BENCH_API_KEY");
        int total = numEndpoints * perEndpoint;
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        AtomicInteger idx = new AtomicInteger(0);
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < 16; t++) {
            tasks.add(() -> {
                while (true) {
                    int n = idx.getAndIncrement();
                    if (n >= total) return null;
                    int ep = (n % numEndpoints) + 1;
                    String body = "{\"event_type\":\"bench.ep." + ep + "\",\"payload\":{\"ep\":" + ep + ",\"seq\":" + n + "}}";
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(15))
                            .header("Authorization", "Bearer " + apiKey)
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", keyPrefix + "-" + n)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                    if (resp.statusCode() != 201) {
                        throw new IllegalStateException("Unexpected status " + resp.statusCode());
                    }
                }
            });
        }
        for (Future<Void> f : pool.invokeAll(tasks)) {
            f.get();
        }
        pool.shutdown();
    }
}
JAVA
javac -d "$TMP_CLS" "$TMP_CLS/SeedMulti.java"
export QUEUEFORGE_BENCH_API_KEY="$API_KEY"

run_multi_bench() {
  local workers="$1"
  local run_num="$2"
  local label="w${workers}_r${run_num}"

  psql_val "TRUNCATE delivery_attempts, deliveries, events, idempotency_keys CASCADE;" >/dev/null
  psql_val "UPDATE endpoints SET circuit_state='CLOSED', consecutive_failures=0, circuit_open_count=0, circuit_open_until=NULL, circuit_deferrals=0;" >/dev/null
  curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/reset" >/dev/null
  curl -fsS -X POST "http://127.0.0.1:${RX_PORT}/receiver/mode" -H "Content-Type: application/json" -d '{"mode":"SUCCEED","signing_secret":""}' >/dev/null

  java -cp "$TMP_CLS" SeedMulti "http://127.0.0.1:${API_PORT}/api/v1/events" "$NUM_ENDPOINTS" "$EVENTS_PER_ENDPOINT" "$label"
  local seeded
  seeded=$(psql_val "SELECT count(*) FROM deliveries;" | tr -d '[:space:]')
  if [ "$seeded" -ne "$TOTAL_EVENTS" ]; then
    echo "Expected $TOTAL_EVENTS seeded deliveries, got $seeded" >&2
    exit 1
  fi
  psql_val "UPDATE deliveries SET next_attempt_at = now() + interval '10 minutes';" >/dev/null

  local -a wpids=()
  for i in $(seq 1 "$workers"); do
    java -Xmx256m -jar "$JAR" --app.role=worker --spring.profiles.active=dev --app.worker.concurrency=8 --app.worker.poll-interval-ms=50 >"/tmp/mbench_${label}_${i}.log" 2>&1 &
    local wp=$!
    wpids+=("$wp")
    PIDS+=("$wp")
  done
  for i in $(seq 1 "$workers"); do
    for _ in $(seq 1 150); do
      if grep -q 'Worker engine started' "/tmp/mbench_${label}_${i}.log" 2>/dev/null; then break; fi
      sleep 0.1
    done
  done

  local t0 t1 elapsed rx wps
  t0=$(date +%s%3N)
  psql_val "UPDATE deliveries SET next_attempt_at = now();" >/dev/null
  wait_delivered "$TOTAL_EVENTS"
  t1=$(date +%s%3N)
  elapsed=$((t1 - t0))
  stop_pids "${wpids[@]}"

  rx=$(curl -fsS "http://127.0.0.1:${RX_PORT}/receiver/status" | python3 -c 'import sys,re; s=sys.stdin.read(); print("unique=" + re.search(r"\"unique_events\":(\d+)",s).group(1), "total_http=" + re.search(r"\"total_requests\":(\d+)",s).group(1), "rejected=" + re.search(r"\"rejected_requests\":(\d+)",s).group(1))')
  wps=$(awk -v n="$TOTAL_EVENTS" -v ms="$elapsed" 'BEGIN { printf "%.2f", n / (ms / 1000.0) }')
  echo "workers=${workers} run=${run_num} endpoints=${NUM_ENDPOINTS} events=${TOTAL_EVENTS} elapsed_ms=${elapsed} deliveries_per_sec=${wps} ${rx}" | tee -a "$OUT_FILE"
  echo "$wps"
}

echo "=== MULTI-ENDPOINT RUNS (3x 1 worker, 3x 4 workers) ===" | tee -a "$OUT_FILE"
W1_LIST=()
for r in $(seq 1 "$RUNS"); do
  line=$(run_multi_bench 1 "$r")
  wps=$(printf '%s\n' "$line" | tail -n 1)
  W1_LIST+=("$wps")
done
W4_LIST=()
for r in $(seq 1 "$RUNS"); do
  line=$(run_multi_bench 4 "$r")
  wps=$(printf '%s\n' "$line" | tail -n 1)
  W4_LIST+=("$wps")
done

summarize() {
  local label="$1"
  shift
  printf '%s\n' "$@" | sort -n | awk -v lbl="$label" '{a[NR]=$1; s+=$1} END {med=a[int((NR+1)/2)]; if (NR%2==0) med=(a[NR/2]+a[NR/2+1])/2; printf "SUMMARY %s runs=%d min=%.2f median=%.2f mean=%.2f max=%.2f deliveries_per_sec\n", lbl, NR, a[1], med, s/NR, a[NR]}' | tee -a "$OUT_FILE"
}

echo "" | tee -a "$OUT_FILE"
summarize "workers=1" "${W1_LIST[@]}"
summarize "workers=4" "${W4_LIST[@]}"

rm -rf "$TMP_CLS" /tmp/mbench_*.log
echo "Saved raw multi-endpoint results to $OUT_FILE"
