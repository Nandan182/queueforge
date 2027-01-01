# Project Log

## 2027-01-01 — Stage 1 Complete
- Audited local Windows environment: JDK 25.0.2 only, no Docker/Podman/WSL distros, no local PostgreSQL, no global Maven/Gradle.
- Installed `gitleaks` v8.30.1 locally via `winget`.
- Initialized Git repo (`main`), added `.gitignore` and `.devcontainer/` (Java 21.0.8, `docker-in-docker`, `sshd`, SHA-256-verified `gitleaks` v8.30.1; removes stale Yarn apt source).
- Created 2-core codespace `queueforge-dev-v67p9q7j7jg5cp7w6` (`basicLinux32gb`, `AMD EPYC 7763`, 2 vCPUs / 1 core 2 threads, 7.8 GiB RAM, 32 GB disk, Linux `6.8.0-1073-azure`).
- Built Stage 1 schema (`V1__init_schema.sql`), API, crypto, SSRF protection, 4-phase worker engine, demo receiver, CLI, and Testcontainers test suite (43/43 passing).

## 2027-01-01 — Pre-Stage 2 Checks (`14934fd`)
- Added Maven Wrapper (`mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties`, `only-script`, Maven `3.10.3`) and `.gitattributes` (LF for `mvnw` and `*.sh`, CRLF for `mvnw.cmd`).
- Audited all SQL statements across `src/main`: confirmed zero paths lock `deliveries` then `endpoints`. Global lock order is `endpoints -> deliveries` to avoid AB-BA deadlocks with `EndpointService.deactivate`.
- Strengthened `ApiAndMultiTenancyIntegrationTest` to assert Tenant B's DB state (`active`, `description`, `encrypted_secret`, delivery `status`, delivery count) remains unchanged after Tenant A's blocked cross-tenant delete, replay, update, rotate, and event fan-out calls.
- Fixed missing-env startup error ordering by moving `StartupValidator.validateEnvironment` into an `ApplicationEnvironmentPreparedEvent` listener in `QueueForgeApplication.main` (previously DataSource/Flyway threw before `@PostConstruct`). Verified real JAR exits `1` with clear `Startup failed: ...` messages for missing `DATABASE_URL`, missing `QUEUEFORGE_MASTER_KEY`, and invalid `QUEUEFORGE_ADMIN_PASSWORD_HASH`.
- Ran `./mvnw -B test` 5 times in a row:
  - Initial 5x run: Run 2/5 failed in `retryDlqAndReplay...` (`next_attempt_at > now()` flaked when `base-retry-delay-ms=50` produced a `1ms` random jitter delay that elapsed before the next query).
  - Fixed root cause in test assertion (without weakening it) to verify persisted backoff `0 < (next_attempt_at - updated_at) <= expectedCapMs + 1.0`.
  - Re-ran `./mvnw -B test` 5 times in a row: **5 / 5 PASS** (`43/43` each: 26s, 25s, 25s, 25s, 25s).

## 2027-01-01 — Stage 2 Complete
- Added `maven-failsafe-plugin` to `pom.xml` so `./mvnw -B verify` runs Stage 1 unit/integration tests, packages the executable JAR, and runs `ChaosCrashRecoveryIT`.
- Implemented real multi-JVM SIGKILL crash-recovery test (`ChaosCrashRecoveryIT`): spawns separate API, Demo Receiver (`SLOW` 6s), Worker A (`concurrency=4`, `lease=2s`), and Worker B JVMs from `target/queueforge-0.1.0-SNAPSHOT.jar` against Testcontainers Postgres 16.
- Caught and fixed a real bug in `WorkerEngine`: `qf-poller` was a daemon thread, so headless `--app.role=worker` JVMs exited immediately after startup; changed `qf-poller` to non-daemon so headless workers stay alive until `SIGTERM`/`SIGKILL`.
- Verified `./mvnw -B verify`:
  - `ApiAndMultiTenancyIntegrationTest`: 5 passed
  - `SsrfAndHmacSecurityTest`: 31 passed
  - `StartupValidatorAndCryptoTest`: 2 passed
  - `WorkerEngineIntegrationTest`: 5 passed
  - `ChaosCrashRecoveryIT`: **1 passed** (`killedLeases=4 totalEvents=12 uniqueEvents=12 totalHttpRequests=16 dedupedDuplicates=4 rejected=0 recoveryElapsedMs=6480`).
- Added reproducible standalone Java 21 benchmark harness (`benchmarks/QueueForgeBenchmark.java` + `benchmarks/run-benchmarks.sh`; `k6` not installed in codespace) and saved raw output to `benchmarks/results-codespace.txt`.
  - Hardware: `AMD EPYC 7763`, 2 vCPUs (1 core, 2 threads), 7.8 GiB RAM, 32 GB disk, Linux `6.8.0-1073-azure`, OpenJDK `21.0.8`, Docker `29.10.2-4`, PostgreSQL `16.16`.
  - Note: `git_commit=a6d52d1` inside `results-codespace.txt` reflects the codespace's un-synced `.git` HEAD; the tested source was commit `14934fd` plus the Stage 2 changes (`WorkerEngine.java`, `pom.xml`, `ChaosCrashRecoveryIT.java`, `benchmarks/*`).
  - Ingestion distinct (2000 reqs, 16 clients, 1 endpoint, worker off): `200.29 RPS`, p50 `73.02 ms`, p95 `140.49 ms`, p99 `205.96 ms`, max `344.72 ms`.
  - Ingestion hot duplicate (1000 reqs, 16 clients): `295.57 RPS`, p50 `47.66 ms`, p95 `93.29 ms`, p99 `224.67 ms`, max `242.08 ms` (`1` event, `1` delivery, `0` stuck rows).
  - Worker drain (1000 events, single endpoint, HMAC-verified loopback, `concurrency=8` per JVM, pre-booted gate): 1 worker `56.68 deliveries/sec` (`17642 ms`), 4 workers `45.18 deliveries/sec` (`22133 ms`), both `1000` unique / `1000` HTTP / `0` rejected. (4 workers were slower on this run because all 1,000 deliveries serialized on a single endpoint row lock `FOR UPDATE` while running 6 JVMs + Postgres on 2 vCPUs.)
  - Circuit breaker (100 events, `max_attempts=5`, `threshold=5`, `cooldown=60s`, `concurrency=1`): `actual_http_calls=5`, `sum_attempt_count=5`, `circuit_deferrals=100`, `99.00%` total calls reduced vs 500 baseline, `100.00%` wasted calls after threshold prevented, `0` retry attempts burned during deferrals.

### Pending (Next Stages — waiting for explicit OK)
- Stage 3: Thymeleaf website, admin console, web security chain, CSRF, rate limiting.
- Stage 4: security scans (`gitleaks`, `OSV-Scanner`, `Semgrep`, `OWASP ZAP`), GitHub Actions CI, `README.md`.
- Note: `.env` exists only in the codespace (`0600`, gitignored).
