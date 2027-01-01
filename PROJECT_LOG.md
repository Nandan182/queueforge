# Project Log

## 2027-01-01 — Stage 1 Complete
- Audited local Windows environment: JDK 25.0.2 only, no Docker/Podman/WSL distros, no local PostgreSQL, no global Maven/Gradle.
- Installed `gitleaks` v8.30.1 locally via `winget`.
- Initialized Git repo (`main`), added `.gitignore` (excludes `.env`, `SPEC.md`, `threat-model/`, build outputs) and `.devcontainer/devcontainer.json` + `.devcontainer/Dockerfile` (Java 21.0.8, `docker-in-docker`, `sshd`, SHA-256-verified `gitleaks` v8.30.1; removes stale Yarn apt source whose missing key broke `docker-in-docker` feature install).
- Created 2-core GitHub Codespace `queueforge-dev-v67p9q7j7jg5cp7w6` (`basicLinux32gb`, 7.8 GiB RAM).
- Verified Java 21.0.8, Docker 29.10.2-4, `gitleaks` 8.30.1, and installed Apache Maven 3.10.3 via SDKMAN.
- Copied `SPEC.md` into codespace without committing it (SHA-256 matched locally and remotely; ignored by `.gitignore`).

### Built (Stage 1)
- Flyway schema `V1__init_schema.sql` (`api_keys`, `endpoints`, `idempotency_keys`, `events`, `deliveries`, `delivery_attempts` with `TIMESTAMPTZ`, check constraints, and indexes; no unique constraint on `(delivery_id, attempt_number)`).
- Config & CLI: `--app.role=all|api|worker|receiver`, fail-fast `StartupValidator` outside `test` profile, `--app.cli=create-api-key --app.key-name=<name>`.
- Crypto & Security: AES-256-GCM endpoint secret encryption with random 12-byte IV and `endpoint_id` AAD, HMAC-SHA256 `v1=<hex>` signer/verifier, stateless Bearer auth with SHA-256 lookup + constant-time comparison, strict tenant isolation (`404` on cross-tenant IDs), generic error responses.
- API: `/api/v1/endpoints` (CRUD, rotate-secret, transactional soft-delete), `/api/v1/events` (bounded 72 KB envelope / 64 KB payload limit, single-tx `READ COMMITTED` idempotency via `ON CONFLICT DO NOTHING`, event fan-out), `/api/v1/deliveries` (list/filter, detail with attempts, replay with `409` guards).
- Worker engine: bounded concurrency semaphore, background heartbeat renewing delivery leases and `HALF_OPEN` probes, 4-phase execution (claim -> prepare with pre-send attempt increment -> outbound OkHttp POST outside DB tx -> fencing-token-guarded finalize), circuit breaker with deferral jitter, crashed-probe takeover, and escalating cooldown.
- SSRF protection: URL validation + parser consistency + strict IPv4/IPv6 CIDR blocking (including `0.0.0.0/8`, `100.64.0.0/10`, `169.254.0.0/16`, `::/128`, `::1/128`, `::ffff:0:0/96`, `64:ff9b::/96`, `64:ff9b:1::/48`, `fc00::/7`, `fe80::/10`, `ff00::/8`), DNS pinning, redirects disabled, HTTP loopback allowed strictly when `dev` profile is active and `prod` is not.
- Local demo receiver (`dev` profile or `--app.role=receiver`): HMAC + 5-minute timestamp check, event deduplication, `SUCCEED`/`FAIL`/`SLOW`/`FLAKY` mode toggle.

### Fixes Made During Stage 1 Verification
- Switched OkHttp Maven coordinate from `okhttp` to `okhttp-jvm` 5.5.1 (required by Maven for OkHttp 5.x).
- Fixed thread-pool barrier deadlock in 100-concurrent duplicate test (24 threads -> 100 threads).
- Isolated `cb-defer-1` in circuit breaker test so earlier retry jobs did not claim ahead of it.
- Excluded `UserDetailsServiceAutoConfiguration` so Spring Security does not log an auto-generated dev password.
- Guarded `SecurityConfig` with `@ConditionalOnWebApplication(type = SERVLET)` after real JAR CLI smoke test caught `HttpSecurity` missing in `WebApplicationType.NONE` modes (`--app.cli` and `--app.role=worker`).
- Removed `mvn -version` from devcontainer `postCreateCommand` because `java:1-21-bookworm` does not pre-install Maven.
- Excluded `worker` role in `DemoReceiverCondition` and added clean CLI stderr reporting on startup failure.

### Verified Results (Real Docker PostgreSQL 16.16 + Testcontainers 1.21.4)
- `mvn -B package`: **43 passed, 0 failed, 0 errors, 0 skipped**.
  - `ApiAndMultiTenancyIntegrationTest`: 5 passed
  - `SsrfAndHmacSecurityTest`: 31 passed
  - `StartupValidatorAndCryptoTest`: 2 passed
  - `WorkerEngineIntegrationTest`: 5 passed
- Real JAR CLI (`--app.cli=create-api-key --app.key-name=smoke-key`) against Docker Compose Postgres 16: exit `0`, 1-line `qf_live_...` output, 64-char SHA-256 hash stored in `api_keys`.
- Real JAR `--app.role=worker`: started headless with worker engine and no Tomcat server.
- Missing required env vars startup: exited `1` (fail-fast).
- `.env` created in codespace (`0600`, random test secrets, ignored by Git, never printed).
- `docker compose down -v` cleaned up smoke test container and volume.
- `gitleaks`: 0 leaks in project files (`gitleaks dir` in codespace flagged only gitignored `.env` lines 3–4).

### Decisions
- Global lock order across multi-table transactions: lock `endpoints` before `deliveries`.
- `allowDevLoopbackHttp` checks both active `dev` profile and absence of `prod` profile.
- `SPEC.md` and `.env` remain excluded from Git.

### Pending (Next Stages — waiting for explicit OK)
- Stage 2: multi-JVM `SIGKILL` crash-recovery test and reproducible load/contention benchmarks.
- Stage 3: Thymeleaf web site, admin console, web security chain, CSRF, rate limiting.
- Stage 4: full security scans (`gitleaks`, `OSV-Scanner`, `Semgrep`, `OWASP ZAP`), GitHub Actions CI, `README.md`.
- Note: consider installing Maven in `.devcontainer/Dockerfile` (or adding Maven Wrapper `./mvnw`) before rebuilding the codespace later.
