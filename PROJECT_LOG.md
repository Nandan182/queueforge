# Project Log

## 2027-01-01 — Stages 1 & 2 Complete
- Stage 1 (`9b80a94`): schema (`V1__init_schema.sql`), API, crypto, SSRF protection, 4-phase worker engine, demo receiver, CLI, 43/43 Testcontainers tests.
- Pre-Stage 2 (`14934fd`): Maven Wrapper (`./mvnw`, Maven `3.10.3`), lock-order audit (`endpoints -> deliveries`), cross-tenant DB state assertions, `ApplicationEnvironmentPreparedEvent` fail-fast validation, backoff assertion fix (5/5 consecutive runs).
- Stage 2 (`1abb5d9`): `ChaosCrashRecoveryIT` (real multi-JVM `SIGKILL`), non-daemon `qf-poller` fix, single-endpoint benchmark saved in `benchmarks/results-codespace.txt` (1w `56.68`/s, 4w `45.18`/s, circuit breaker `99.00%` total / `100.00%` post-threshold wasted calls prevented).

## 2027-01-01 — Pre-Stage 3: 20-Endpoint Benchmark (Codespace Synced to `1abb5d9`)
- Synced codespace git checkout to `1abb5d9` via `git bundle` (no credentials stored in codespace).
- Added `benchmarks/run-multi-endpoint-benchmark.sh` and preserved `benchmarks/results-codespace.txt` untouched.
- Ran 1,000 events across 20 endpoints (50 events each, `concurrency=8` per worker JVM, pre-booted gate, 3 runs each) against Docker Compose PostgreSQL `16.16` on `AMD EPYC 7763` (2 vCPUs / 1 core 2 threads, `7.8Gi` RAM, `32G` disk, Linux `6.8.0-1073-azure`, OpenJDK `21.0.8`). Saved raw output to `benchmarks/results-multi-endpoint-codespace.txt` (`git_commit=1abb5d9`):
  - **1 worker JVM:** `76.98`, `77.17`, `85.17` deliveries/sec (**median `77.17`**, mean `79.77`).
  - **4 worker JVMs:** `71.99`, `73.31`, `73.03` deliveries/sec (**median `73.03`**, mean `72.78`).
  - Note: spreading across 20 endpoints lifted 1w from `56.68` → `77.17` (+36.2%) and 4w from `45.18` → `73.03` (+61.6%), shrinking the 4w-vs-1w gap from -20.3% to -5.4%. On 2 vCPUs with fast loopback HTTP, running 6 JVMs + Postgres remains CPU/context-switch-bound rather than I/O-bound.
  - Note: workers still decrypt and HMAC-SHA256 sign every delivery; DemoReceiver skips single-secret verification in this 20-endpoint run because each endpoint has its own unique AES-256-GCM secret.

## 2027-01-01 — Stage 3 Complete (Website & Admin Console)
- Added `spring-boot-starter-thymeleaf`, `RateLimitService` + `RateLimitFilter` (`429` + `Retry-After` on `POST /login` and `/api/v1/**`), BCrypt `AdminUserConfig`, and separate Spring Security filter chains:
  - Order 1 (`/api/v1/**`): stateless Bearer auth + API rate limit + strict CSP `default-src 'none'`.
  - Order 2 (`/receiver/**`): stateless webhook target (only registered under `dev` profile or `app.role=receiver`).
  - Order 3 (web UI): session auth against `QUEUEFORGE_ADMIN_PASSWORD_HASH`, CSRF on all forms, login rate limit, `HttpOnly` + `SameSite=Lax` cookies (`SESSION_COOKIE_SECURE` configurable), strict CSP `default-src 'self'; script-src 'self'; style-src 'self'` (zero `'unsafe-inline'`, zero inline `style=` attributes, zero `th:utext`).
- Built public pages (`/`, `/docs`, `/about`, `/privacy`, `/terms`, `/login`, custom `404` & error pages) with explicit independent student portfolio disclaimer and zero invented company info, plus animated SVG delivery-flow diagram on Home.
- Built Admin Console pages across all API keys (`/admin`, `/admin/api/summary`, `/admin/deliveries`, `/admin/deliveries/{id}`, `/admin/endpoints`, `/admin/dlq`, and `dev`-only `/admin/receiver`).
- Designed Obsidian Slate + Signal Amber theme (dark default, persistent light/dark toggle, status colors always paired with text labels, responsive mobile layout, accessible focus outlines and skip link).
- Added `screenshots/` to `.gitignore`.

### Real Bugs Caught & Fixed During Stage 3 Verification
- `RateLimitFilter` checked `request.getServletPath()`, which is empty under MockMvc; switched to `getRequestURI()` minus context path.
- `WebSecurityAndUiIntegrationTest` collided with `PostgresTestBase`'s `admin-password-hash` `@DynamicPropertySource` key; gave it an isolated property source.
- **Critical login bug caught by Playwright screenshots:** `AdminUserConfig` reused a single `UserDetails` instance, and Spring Security's `ProviderManager` called `eraseCredentials()` on it after login #1, wiping the password hash for every subsequent login. Fixed to build a fresh `UserDetails` per lookup and added a second consecutive login test.
- Scoped `GlobalExceptionHandler` to `io.queueforge.api` so web UI 404s render HTML instead of JSON.
- Removed all 31 inline `style=` attributes to satisfy strict `style-src 'self'` CSP, fixed `main { flex: 1 }` stretching `.auth-card` on `login`/`404`, nudged SVG pulsing dot spacing, and switched `.break-all` to `overflow-wrap: anywhere; word-break: break-word`.

### Verified Results (Initial Stage 3)
- `./mvnw -B verify`: **49 passed, 0 failed, 0 errors, 0 skipped**.
  - `ApiAndMultiTenancyIntegrationTest`: 5 passed
  - `SsrfAndHmacSecurityTest`: 31 passed
  - `StartupValidatorAndCryptoTest`: 2 passed
  - `WebSecurityAndUiIntegrationTest`: 5 passed (includes public pages, CSP, 404, consecutive BCrypt logins, CSRF rejection, `429` rate limits on `/login` & `/api/v1/**`, cross-key admin visibility, XSS escaping, bulk replay)
  - `WorkerEngineIntegrationTest`: 5 passed
  - `ChaosCrashRecoveryIT`: 1 passed (`recoveryElapsedMs=1710`, `killedLeases=4`, `uniqueEvents=12`, `dedupedDuplicates=4`, `rejected=0`)
- Playwright Chromium screenshots captured locally over private port forward `127.0.0.1:18080`: **39 PNGs** (13 pages × `dark`, `light`, `mobile` `390x844`) saved to gitignored `screenshots/`. Zero CSP errors, zero JS page errors, zero horizontal overflow (only expected 404 console resource message on `/does-not-exist-preview`). Visually inspected dark, light, and mobile screenshots.
- Cleaned up demo app, ephemeral `/tmp/qf_demo_admin_pw`, and Docker Compose smoke DB.

## 2027-01-01 — Stage 3 Review Fixes Complete
- **Home diagram corrected to match code:** Circuit breaker `OPEN` now routes back to the `PostgreSQL Queue` (`defer (0 tries burned)`), not DLQ; `Retry + Backoff` returns to the queue for attempts 1–4; `Dead-Letter Queue` is reached only after 5 failed attempts; `Heartbeat` is wired bidirectionally to `Worker Lease`.
- **Plain-English hero & structure:** Updated headline (`"Webhooks that don't get lost when servers crash."`) and subtitle, added 3-step `"How it works"` section, moved technical cards lower into `"Under the hood"`, and removed `"delivery-pipeline.svg"` and `"BETA"` badge.
- **Larger responsive animated diagram:** Built large desktop horizontal SVG (`flow-svg-desktop`, `viewBox="0 0 1040 420"`) with animated `msg #42` fail (`500 · retry`) -> retry via queue -> succeed (`200 · done`) packet, plus readable vertical mobile SVG (`flow-svg-mobile`, `viewBox="0 0 360 720"`) including the `Breaker (OPEN→defer)` node and `TTL beat` box. Added `@media (prefers-reduced-motion: reduce)` handling, `-2s` animation offset so the story packet is visible on load, and `var(--accent-fg)` badge text for contrast in both themes.
- **Dashboard & nav polish:** Removed duplicate badges on stat cards (single colored dot + label), added CSP-safe SVG `"Delivery Status Breakdown"` stacked bar chart + legend (updated by the 3s live poller via safe DOM APIs), added `"Recent Activity"` table (latest 12 `delivery_attempts`), stacked `Active Worker Leases` and `Recent Activity` full-width to eliminate empty stretched whitespace, highlighted `Admin` in top nav via `aria-current="page"`, and hid `"Admin Sign In"` across layout/CTA when `isAdminSignedIn` is true.
- **Dev-only sample seeder:** Added `DevSampleDataSeeder` (`@Profile("dev")`, `@ConditionalOnProperty(name = "app.dev.seed-sample-data", havingValue = "true")`, guards against `test`/`prod` profiles, idempotent empty-table check, static SQL only). Seeds 50 deliveries (`33` `DELIVERED`, `8` `DEAD_LETTER`, `7` `PENDING`, `2` `IN_FLIGHT`) and 69 attempts across 3 API keys and 4 endpoints (`CLOSED`, `OPEN` with 19 deferrals, `HALF_OPEN` with 6 deferrals, `INACTIVE`).
- **CSP & test checks:** `0` inline `style=` attributes, `0` `th:utext` occurrences, strict `default-src 'self'; script-src 'self'; style-src 'self'` headers retained. Expanded `WebSecurityAndUiIntegrationTest` to assert copy, diagram presence, nav highlight, hidden sign-in state, chart, and activity panel.
- **Verified results (post-polish):**
  - `./mvnw -B verify`: **49 passed, 0 failed, 0 errors, 0 skipped** (`WorkerEngineIntegrationTest`: 5, `StartupValidatorAndCryptoTest`: 2, `SsrfAndHmacSecurityTest`: 31, `ApiAndMultiTenancyIntegrationTest`: 5, `WebSecurityAndUiIntegrationTest`: 5, `ChaosCrashRecoveryIT`: 1 — `killedLeases=4`, `totalEvents=12`, `uniqueEvents=12`, `totalHttpRequests=16`, `dedupedDuplicates=4`, `rejected=0`, `recoveryElapsedMs=6406`).
  - Playwright Chromium screenshots re-captured over private port forward `127.0.0.1:18080`: **39 PNGs** saved to gitignored `screenshots/` (zero CSP errors, zero JS page errors, zero horizontal overflow; only expected 404 resource log on `/does-not-exist-preview`). Visually inspected `dark`/`light`/`mobile` for `home` and `admin-dashboard`, plus `dark` `admin-deliveries`, `admin-dlq`, and `admin-endpoints`.
  - Cleaned up demo app process, ephemeral password file, log file, and Docker Compose DB (`0` containers left running).

## 2027-01-01 — Stage 4 Complete (Home Diagram Fix, Threat Model, Spring Boot 4.1.4 Upgrade, Security Scans, CI & README)
- **Home diagram fix (desktop & mobile):** Removed the stray `pulse-dot` circle from `Heartbeat` (desktop) and `TTL beat` (mobile). Re-routed wires cleanly outside boxes and shifted edge labels (`defer (0 tries burned)`, `OPEN`, `2xx OK`, `Fail (try 1–4)`, `Back to queue`, `After 5 fails`, flat replay rail label, and mobile `Retry 1–4` / `After 5 fails`) so zero lines cross any label. Updated `msg #42` / `#42` keyframes to glide strictly inside open wire corridors and hide while passing through node boxes, guaranteeing it never covers box text. Visually inspected `dark`, `light`, and `mobile` captures.
- **Quick threat model (`grim-prompter`, stored locally in gitignored `threat-model/`):** Reviewed 22 core files across `api`, `web`, and `event-driven` lenses. Fixed two real Low/Medium hardening gaps:
  - `RateLimitService.java`: fail closed (`429`) if unseen keys arrive when `buckets.size() >= MAX_BUCKETS` even after expired-entry eviction.
  - `RateLimitFilter.java`: bound Bearer header length (`<= 263` chars) before hashing for rate-limit buckets.
- **Chaos test race fix:** In `ChaosCrashRecoveryIT`, booting Worker B's JVM on 2 vCPUs occasionally exceeded Worker A's 6s `SLOW` delay before `SIGKILL` fired; raised `SLOW` delay to `18000ms` and worker `read-timeout-ms` to `20000ms`. On the faster GitHub Actions runner (`run 53151571470`), Worker B finished reclaiming before Worker A's 4 orphaned `SLOW` receiver threads woke from `Thread.sleep(18000)` to record `duplicate_requests`; added a bounded `25s` poll loop waiting for `unique_events == totalEvents && duplicate_requests == totalRequests - totalEvents` while keeping all assertions strict.
- **Dependency vulnerability remediation (`Spring Boot 3.5.16` → `4.1.4`):**
  - Initial `OSV-Scanner` run on `pom.xml` flagged **33 known vulnerabilities (`10` Critical, `9` High, `14` Medium)** on `Spring Boot 3.5.16` (3.5.x reached OSS EOL June 30, 2026).
  - Upgraded to `spring-boot-starter-parent:4.1.4` (Spring Framework `7.0.12`, Spring Security `7.1.4`, Tomcat `11.0.30`, PostgreSQL JDBC `42.7.15`, Jackson `3`, Flyway `12.4.0`, `log4j-api 2.25.6`, `jackson-2-bom 2.21.10`, `commons-compress 1.28.0`), updated modular starters (`webmvc`, `flyway`, `webmvc-test`, `security-test`, `restclient`, `resttestclient`), Jackson 3 imports, `HttpStatus.CONTENT_TOO_LARGE`, and relative `/login` redirect assertion.
  - Re-ran `OSV-Scanner` on `pom.xml`: **`No issues found`**.
- **Web security headers:** Added `Permissions-Policy`, `Cross-Origin-Opener-Policy: same-origin`, `Cross-Origin-Resource-Policy: same-origin`, and `Cross-Origin-Embedder-Policy: require-corp` to `SecurityConfig.java`, clearing all 4 Low warnings from the initial `OWASP ZAP` baseline scan.
- **Security scans verified:**
  - `gitleaks` (`8.30.1`): `0` leaks.
  - `OSV-Scanner` (`ghcr.io/google/osv-scanner:latest` on `pom.xml`): `No issues found`.
  - `Semgrep` CE (`semgrep/semgrep`, `--metrics=off`, `p/java`, `p/security-audit`, `p/javascript`): `0` findings across `75` files / `178` rules.
  - `OWASP ZAP` baseline (`ghcr.io/zaproxy/zaproxy:stable` against local `dev` 50-message demo): `FAIL-NEW: 0`, `PASS: 64`, `0` High/Medium/Low warnings (`4` Informational notices only).
- **Final test run (`./mvnw -B verify` on Spring Boot `4.1.4`):** **49 / 49 passed** (`WorkerEngineIntegrationTest`: 5, `StartupValidatorAndCryptoTest`: 2, `SsrfAndHmacSecurityTest`: 31, `ApiAndMultiTenancyIntegrationTest`: 5, `WebSecurityAndUiIntegrationTest`: 5, `ChaosCrashRecoveryIT`: 1 — `workerA=worker-19794@codespaces-404aca-aeb73e93 killedLeases=4 totalEvents=12 uniqueEvents=12 totalHttpRequests=16 dedupedDuplicates=4 rejected=0 recoveryElapsedMs=18300`).
- **CI & documentation:** Added `.github/workflows/ci.yml` (`tests`, `gitleaks`, `osv-scanner` on every push & PR, minimal `contents: read` permissions). Added `docs/images/home.png` and `docs/images/dashboard.png` (synthetic demo data only) and wrote `README.md` (problem statement, Mermaid diagram, trade-offs, honest benchmark tables with hardware noting 4 workers were not faster than 1 and that the 99% circuit breaker figure comes from a non-recovering endpoint, `SIGKILL` summary, scanner results, local run steps, env vars, and Neon hosting notes).

### Remaining for Neon / Cloud Hosting
- Configure Neon JDBC SSL URL (`?sslmode=require`), `SESSION_COOKIE_SECURE=true`, trusted forwarded-IP strategy behind HTTPS proxy, never enable `dev` profile / seeder / demo receiver publicly, add backup/retention policy and master-key rotation support, and externalize rate limiting if scaling to multiple API replicas.
