# QueueForge

**QueueForge** is a fault-tolerant, multi-tenant, idempotent webhook delivery engine built with **Java 21**, **Spring Boot 4.1.4**, **PostgreSQL 16**, **Flyway**, **Spring JDBC**, **OkHttp 5.5.1**, **Thymeleaf**, and plain CSS/JS — with **no Redis, no Kafka, and no React**.

> **Portfolio disclaimer:** QueueForge is an independent student portfolio project, not a commercial SaaS or registered company. Screenshots below show synthetic `dev`-profile demo data only.

---

## Problem Statement

Sending webhooks directly inside an API request handler fails in predictable ways:

- If a downstream receiver goes down or times out, events are dropped or API latency spikes.
- If a client retries a timed-out `POST`, duplicate events fan out to subscribers.
- If a worker crashes mid-delivery, jobs stall forever or two workers overwrite each other's state.
- If an attacker registers an internal URL, redirects, or DNS-rebinding domain, the worker leaks internal network access (SSRF).
- If a dead endpoint stays subscribed, workers hammer it relentlessly and burn retry attempts on every queued message.

QueueForge solves these guarantees inside **PostgreSQL** using explicit transactions, row-level locking, fencing lease tokens, pre-send attempt counting, DNS-pinned SSRF checks, and a per-endpoint circuit breaker.

---

## Screenshots (Demo Data Only)

### Home Page
![QueueForge Home Page showing plain-English overview and animated webhook delivery diagram](docs/images/home.png)

### Operations Dashboard (50 Seeded Demo Messages)
![QueueForge Admin Operations Dashboard showing status breakdown chart, active worker leases, recent activity, and circuit breakers](docs/images/dashboard.png)

---

## Architecture

```mermaid
flowchart LR
    C["Client App<br/>(Bearer API Key + Idempotency-Key)"] -->|POST /api/v1/events| API["Ingest API<br/>(72 KB envelope / 64 KB payload cap)"]
    API -->|1 READ COMMITTED tx| DB[("PostgreSQL 16<br/>events · idempotency_keys · deliveries")]
    DB -->|Phase 1: FOR UPDATE SKIP LOCKED| W["Worker Engine<br/>(bounded slots, no DB lock during HTTP)"]
    HB["Heartbeat Scheduler<br/>(renews TTL every lease/3)"] <-->|extends lease_expires_at| W
    W -->|Phase 2: circuit OPEN| CB["Circuit Breaker<br/>(defers to PENDING, 0 attempts burned)"]
    CB -->|next_attempt_at > now() + jitter| DB
    W -->|Phase 3: HMAC-SHA256 + DNS-pinned OkHttp| RX["Receiver HTTPS Endpoint<br/>(redirects disabled)"]
    RX -->|2xx OK| OK["DELIVERED<br/>(circuit CLOSED)"]
    W -->|Phase 4: fail try 1–4| RT["Retry + Full-Jitter Backoff"]
    RT -->|PENDING + backoff| DB
    W -->|Phase 4: after 5 failed tries| DLQ["DEAD_LETTER<br/>(full attempt history kept)"]
    DLQ -->|Manual or bulk replay| DB
```

### 4-Phase Worker Protocol
1. **Claim (DB only):** Locks up to `availableSlots = concurrency - activeClaimedCount` due rows (`PENDING` or expired `IN_FLIGHT`) using `FOR UPDATE SKIP LOCKED`, mints a fresh `lease_token` UUID, commits, and registers each job with the heartbeat scheduler.
2. **Prepare (DB only, lock order `endpoints -> deliveries`):** Checks endpoint activation, dead-letters expired poison-pill rows with `attempt_count >= max_attempts`, enforces circuit-breaker deferral (`OPEN` or active `HALF_OPEN` probe returns to `PENDING` with `0` retry attempts burned), and increments `attempt_count` **before** sending HTTP.
3. **Send (outside any DB transaction):** Decrypts the endpoint secret (AES-256-GCM with `endpointId` as AAD), signs `{event_id}.{unix_timestamp}.{raw_payload}` with `HMAC-SHA256`, resolves and validates DNS once, pins those exact IP addresses in OkHttp with connection pooling disabled, and sends with redirects disabled.
4. **Finalize (DB only, fenced by `lease_token`):** Updates `deliveries` strictly `WHERE id = ? AND lease_token = ?`, appends a `delivery_attempts` row (never overwritten on replay), updates delivery status and circuit breaker state, and releases the slot.

---

## Design Trade-Offs

| Decision | Why | Trade-Off |
| --- | --- | --- |
| **PostgreSQL `FOR UPDATE SKIP LOCKED` vs. Kafka / Redis** | Single transactional boundary for idempotency, event storage, fan-out, and queueing; zero extra infrastructure to operate or reconcile. | Lower peak throughput and higher row-lock contention than Kafka at high scale, especially on hot single-endpoint queues. |
| **Fencing lease tokens (`lease_token`)** | A slow or paused worker whose lease expired cannot overwrite a newer worker's `DELIVERED` or retry state when it wakes up. | Requires every finalize update and heartbeat renewal to carry and check `lease_token`. |
| **Pre-send attempt counting** | Protects against poison-pill deliveries that OOM or crash the worker JVM before HTTP finishes — expired leases with `attempt_count >= max_attempts` go straight to `DEAD_LETTER` without another HTTP call. | A crash during send consumes one attempt, slightly shrinking retry budget if workers crash repeatedly. |
| **Single-transaction idempotency** | `INSERT ... ON CONFLICT DO NOTHING` uses PostgreSQL's unique-index lock to serialize concurrent duplicates with zero `IN_PROGRESS` rows left behind on crashes. | Under heavy duplicate hammering on the same key, concurrent requests wait on the same index row until the first transaction commits. |
| **At-least-once delivery** | Webhooks cannot achieve distributed exactly-once across external HTTP receivers (network drops after the receiver commits `200`). | Downstream consumers must deduplicate using `X-QueueForge-Event-Id`. |
| **Consistent lock order (`endpoints -> deliveries`)** | Every transaction that touches both tables (`prepareJob`, `finalizeJob`, `deactivate`, `replay`) locks `endpoints` before `deliveries`, eliminating cross-table deadlocks. | Replay looks up `endpoint_id` first before acquiring locks in order. |

---

## Benchmarks (Measured on GitHub Codespaces)

All measurements were run against **real Docker Compose PostgreSQL 16.16** using the standalone Java 21 harness in [`benchmarks/QueueForgeBenchmark.java`](benchmarks/QueueForgeBenchmark.java) (`k6` was not installed).

**Hardware & Software Environment (both benchmark files):**
- **Host:** Linux `6.8.0-1073-azure` x86_64 (`basicLinux32gb` Codespace)
- **CPU:** `AMD EPYC 7763 64-Core Processor` — **2 vCPUs** (`1` core, `2` threads)
- **RAM / Disk:** `7.8 GiB` RAM, `32 GB` disk (`0 B` swap)
- **Runtime:** OpenJDK `21.0.8`, Docker `29.10.2-4` (API `1.57`), PostgreSQL `16.16`

### A. Ingestion Throughput & Latency (16 concurrent clients, 1 endpoint, worker off)
Source: [`benchmarks/results-codespace.txt`](benchmarks/results-codespace.txt) (`git_commit=a6d52d1`)

| Mode | Requests | Errors | Elapsed (ms) | RPS | p50 (ms) | p95 (ms) | p99 (ms) | DB Result |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| Distinct keys | 2,000 | 0 | 9,985.3 | **200.29** | 73.02 | 140.49 | 205.96 | 2,000 events, 2,000 deliveries |
| Hot duplicate key | 1,000 | 0 | 3,383.3 | **295.57** | 47.66 | 93.29 | 224.67 | 1 event, 1 delivery, 0 stuck rows |

### B. Worker Delivery Throughput (1,000 events, `concurrency=8` per worker JVM)

> **Honest result:** **4 worker JVMs were not faster than 1 worker JVM** in either benchmark on this 2-vCPU machine. Running API + receiver + PostgreSQL + 4 separate worker JVMs over fast loopback HTTP makes the box CPU/context-switch-bound rather than I/O-bound.

Single-endpoint run ([`benchmarks/results-codespace.txt`](benchmarks/results-codespace.txt), `git_commit=a6d52d1`, HMAC-verified loopback HTTP):

| Workers | Events | Elapsed (ms) | Deliveries/sec | Unique | Total HTTP | Rejected |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 1,000 | 17,642 | **56.68** | 1,000 | 1,000 | 0 |
| 4 | 1,000 | 22,133 | **45.18** | 1,000 | 1,000 | 0 |

20-endpoint run, 3 runs each ([`benchmarks/results-multi-endpoint-codespace.txt`](benchmarks/results-multi-endpoint-codespace.txt), `git_commit=1abb5d9`, 50 events/endpoint, `poll_interval_ms=50`; workers decrypt and HMAC-sign each delivery with per-endpoint secrets, receiver skips single-secret verification):

| Workers | Run 1 | Run 2 | Run 3 | Median (deliv/s) | Mean (deliv/s) | Min–Max |
| ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 1 | 76.98 | 77.17 | 85.17 | **77.17** | 79.77 | 76.98–85.17 |
| 4 | 71.99 | 73.31 | 73.03 | **73.03** | 72.78 | 71.99–73.31 |

Spreading deliveries across 20 endpoints lifted 1 worker from `56.68` → `77.17`/s and 4 workers from `45.18` → `73.03`/s (shrinking the 4-worker penalty from `-20.3%` to `-5.4%`), though 4 workers remained slightly slower than 1 on 2 vCPUs.

### C. Circuit Breaker Wasted HTTP Call Prevention
Source: [`benchmarks/results-codespace.txt`](benchmarks/results-codespace.txt) (`100` events, `max_attempts=5`, `threshold=5`, `cooldown=60s`, `concurrency=1`)

> **Important caveat:** The **99.00%** reduction figure comes from a synthetic **endpoint that never recovers** during the test window. Real flaky endpoints that recover and re-fail during `HALF_OPEN` probes will send probe traffic on each cooldown expiry.

| Actual HTTP Calls | Sum `attempt_count` | Circuit Deferrals | Baseline Without CB (`100 × 5`) | Total Calls Reduced | Post-Threshold Wasted Calls Prevented |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 5 | 5 | 100 | 500 | **99.00%** | **100.00%** |

---

## Multi-JVM `SIGKILL` Crash Recovery

[`ChaosCrashRecoveryIT`](src/test/java/io/queueforge/ChaosCrashRecoveryIT.java) spawns separate JVMs for API, Demo Receiver (`SLOW` mode, `18s` delay), Worker A (`lease-millis=2000`, `read-timeout-ms=20000`), and Worker B against a real Testcontainers PostgreSQL 16 container:

1. Worker A claims 4 events and holds their `IN_FLIGHT` leases via heartbeat while Worker B starts.
2. Worker A is killed mid-delivery with `destroyForcibly()` (`SIGKILL`).
3. Receiver switches to `SUCCEED` mode; Worker B reclaims the expired leases with fresh `lease_token` UUIDs and delivers all 12 events.

Latest verified run (Spring Boot `4.1.4`):
```text
CHAOS_RESULT workerA=worker-19794@codespaces-404aca-aeb73e93 killedLeases=4 totalEvents=12 uniqueEvents=12 totalHttpRequests=16 dedupedDuplicates=4 rejected=0 recoveryElapsedMs=18300
```
All 12 unique events delivered, 4 repeated in-flight requests cleanly deduplicated by `X-QueueForge-Event-Id`, 0 rejected signatures, and 0 stale `lease_token` overwrites.

---

## Security & Test Results

- **Dependency upgrade:** `OSV-Scanner` flagged 33 advisories (`10` Critical, `9` High, `14` Medium) on the initial `Spring Boot 3.5.16` baseline (3.5.x reached OSS EOL June 30, 2026). QueueForge was upgraded to **`Spring Boot 4.1.4`** (Spring Framework `7.0.12`, Spring Security `7.1.4`, Tomcat `11.0.30`, PostgreSQL JDBC `42.7.15`, Jackson `3`, Flyway `12.4.0`, `log4j-api 2.25.6`, `commons-compress 1.28.0`) — reducing `OSV-Scanner` to **0 findings**.
- **Test suite (`./mvnw -B verify`):** **49 / 49 passed** (`0` failures, `0` errors, `0` skipped)
  - `WorkerEngineIntegrationTest`: `5`
  - `StartupValidatorAndCryptoTest`: `2`
  - `SsrfAndHmacSecurityTest`: `31`
  - `ApiAndMultiTenancyIntegrationTest`: `5`
  - `WebSecurityAndUiIntegrationTest`: `5`
  - `ChaosCrashRecoveryIT`: `1`
- **Secret scan (`gitleaks` `8.30.1`):** `0` leaks.
- **Dependency scan (`ghcr.io/google/osv-scanner:latest` on `pom.xml`):** `No issues found`.
- **SAST (`semgrep/semgrep` Community Edition, `--metrics=off`, `p/java`, `p/security-audit`, `p/javascript`):** `0` findings across `75` files / `178` rules.
- **DAST (`ghcr.io/zaproxy/zaproxy:stable` baseline scan against local `dev` demo):** `FAIL-NEW: 0`, `PASS: 64`, `0` High/Medium/Low warnings (`4` Informational notices: `Non-Storable Content`, `Authentication Request Identified`, `Session Management Response Identified`, and harmless JS comment match on `queueforge.js`).
- **Hardening added:** Strict CSP (`default-src 'self'; script-src 'self'; style-src 'self'`, zero `'unsafe-inline'`, zero inline `style=` or `th:utext`), `Permissions-Policy`, `COOP: same-origin`, `CORP: same-origin`, `COEP: require-corp`, `X-Frame-Options: DENY`, `nosniff`, CSRF on all forms, `BCrypt(12)`, and bounded fail-closed rate limiting (`429` + `Retry-After`).

---

## Local Run Steps

### 1. Prerequisites
- Java 21, Docker (with Compose), `openssl` (for generating local keys)

### 2. Configure `.env` (never commit `.env`)
```bash
cp .env.example .env
# Generate a 32-byte base64 master key:
openssl rand -base64 32
# Generate a BCrypt hash for the admin console password (e.g. htpasswd -nbBC 12 "" '<your-password>' | cut -d: -f2)
```

### 3. Start PostgreSQL and Build
```bash
docker compose up -d
./mvnw -B package -DskipTests
```

### 4. Create an API Key (One-Shot CLI)
The raw key is printed **once** to stdout; only `key_prefix` and SHA-256 `key_hash` are stored in `api_keys`.
```bash
set -a; . ./.env; set +a
java -jar target/queueforge-0.1.0-SNAPSHOT.jar \
  --app.cli=create-api-key \
  --app.key-name=orders-local
```

### 5. Run QueueForge
Standard local mode (with built-in dev demo receiver):
```bash
java -jar target/queueforge-0.1.0-SNAPSHOT.jar \
  --app.role=all \
  --spring.profiles.active=dev
```
Optional — seed 50 synthetic demo messages on an empty dev database:
```bash
java -jar target/queueforge-0.1.0-SNAPSHOT.jar \
  --app.role=all \
  --spring.profiles.active=dev \
  --app.dev.seed-sample-data=true
```
Open `http://127.0.0.1:8080` (public pages + `/docs`) and `http://127.0.0.1:8080/admin` (Admin Console).

### 6. Crash-Recovery Walkthrough
1. Start the app with `--spring.profiles.active=dev` and open `/admin/receiver`.
2. Switch the Demo Receiver mode to **`SLOW`** (`delay_ms=15000`) or **`FAIL`** (`500`).
3. Send a test event from `/admin/receiver` or via `POST /api/v1/events` with an `Idempotency-Key`.
4. Watch the delivery appear under **Active Worker Leases** (`IN_FLIGHT`), or trip the endpoint circuit breaker to **`OPEN`** (subsequent deliveries defer back to `PENDING` without burning retry attempts).
5. Switch back to **`SUCCEED`** (or kill a standalone `--app.role=worker` JVM and start another) and watch deliveries complete cleanly — or replay exhausted jobs from `/admin/dlq` while preserving all previous attempt history.

### 7. Verify Tests
```bash
./mvnw -B verify
```

---

## Environment Variable Reference

| Variable | Required | Default | Notes |
| --- | :---: | --- | --- |
| `DATABASE_URL` | Yes | — | JDBC URL starting with `jdbc:postgresql://`. For Neon, append `?sslmode=require`. |
| `DATABASE_USERNAME` | Yes | — | PostgreSQL username. |
| `DATABASE_PASSWORD` | Yes | — | PostgreSQL password. |
| `QUEUEFORGE_MASTER_KEY` | Yes | — | Base64-encoded **32-byte** AES-256-GCM master key for endpoint signing secrets. |
| `QUEUEFORGE_ADMIN_PASSWORD_HASH` | Yes | — | Valid BCrypt hash (`$2a$`, `$2b$`, or `$2y$`) for the `admin` console account. |
| `SERVER_PORT` | No | `8080` | HTTP port. |
| `SESSION_COOKIE_SECURE` | No | `false` | Set to `true` when serving over HTTPS. |
| `DB_POOL_MAX` / `DB_POOL_MIN` | No | `16` / `2` | HikariCP pool bounds. |
| `API_RATE_LIMIT_PER_MIN` | No | `120` | Fixed 60s window limit per Bearer key hash prefix (or IP). |
| `LOGIN_RATE_LIMIT_PER_MIN` | No | `10` | Fixed 60s window limit on `POST /login` per client IP. |
| `QUEUEFORGE_RECEIVER_SECRET` | No | `""` | Optional secret for the `dev`/receiver-only Demo Receiver. |

Runtime flags: `--app.role=all|api|worker|receiver` (default `all`), `--app.cli=create-api-key --app.key-name=<name>`, `--app.dev.seed-sample-data=true` (`dev` profile only, empty DB only).

---

## Remaining Work for Neon / Cloud Hosting

- Use Neon's pooled or direct TLS JDBC URL (`jdbc:postgresql://<host>/<db>?sslmode=require`).
- Set `SESSION_COOKIE_SECURE=true` behind HTTPS termination and configure trusted reverse-proxy IP forwarding (`server.forward-headers-strategy`) so rate limiting keys on real client IPs instead of the proxy address.
- Never activate the `dev` profile, `--app.dev.seed-sample-data=true`, or expose `--app.role=receiver` publicly in production (demo receiver control routes are intentionally unauthenticated for local chaos tests).
- Add scheduled backups, retention/pruning for old `idempotency_keys` / `delivery_attempts`, and optional secret-key rotation support for `QUEUEFORGE_MASTER_KEY`.
- If running multiple API replicas in production, back rate limiting with a shared store or upstream gateway rather than per-JVM memory.
