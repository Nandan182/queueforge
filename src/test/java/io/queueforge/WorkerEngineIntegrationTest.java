package io.queueforge;

import tools.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.queueforge.config.AppProperties;
import io.queueforge.crypto.SecretEncryptionService;
import io.queueforge.crypto.WebhookSigner;
import io.queueforge.service.ApiKeyService;
import io.queueforge.service.DeliveryService;
import io.queueforge.service.EndpointService;
import io.queueforge.service.EventService;
import io.queueforge.worker.WebhookHttpClient;
import io.queueforge.worker.WorkerEngine;
import io.queueforge.worker.WorkerJobRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.worker.enabled=false",
                "app.role=all",
                "app.worker.base-retry-delay-ms=50",
                "app.worker.max-retry-delay-ms=200",
                "app.worker.circuit.failure-threshold=5",
                "app.worker.circuit.base-cooldown-ms=1000",
                "app.worker.circuit.max-cooldown-ms=10000"
        }
)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"test", "dev"})
class WorkerEngineIntegrationTest extends PostgresTestBase {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private EndpointService endpointService;

    @Autowired
    private EventService eventService;

    @Autowired
    private DeliveryService deliveryService;

    @Autowired
    private WorkerJobRepository workerRepo;

    @Autowired
    private SecretEncryptionService encryptionService;

    @Autowired
    private WebhookHttpClient httpClient;

    @Autowired
    private AppProperties appProperties;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private UUID tenantId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE delivery_attempts, deliveries, events, idempotency_keys, endpoints, api_keys CASCADE");
        tenantId = apiKeyService.createApiKey("worker-test").id();
    }

    @Test
    void boundedConcurrencyAndHeartbeatKeepLongJobsOwnedWithoutReclaim() throws Exception {
        AtomicInteger activeHttp = new AtomicInteger(0);
        AtomicInteger maxInFlightObserved = new AtomicInteger(0);
        AtomicInteger totalCalls = new AtomicInteger(0);

        HttpServer slowServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        slowServer.createContext("/slow", exchange -> {
            totalCalls.incrementAndGet();
            int cur = activeHttp.incrementAndGet();
            maxInFlightObserved.accumulateAndGet(cur, Math::max);
            try {
                // Sample DB IN_FLIGHT count while slow request runs (> 1.5x 600ms lease = 1100ms)
                Thread.sleep(1100);
                byte[] resp = "ok".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                activeHttp.decrementAndGet();
                exchange.close();
            }
        });
        var slowExec = Executors.newFixedThreadPool(4);
        slowServer.setExecutor(slowExec);
        slowServer.start();

        WorkerEngine engine = buildWorkerEngine(2, 600L, 50L);
        try {
            String url = "http://127.0.0.1:" + slowServer.getAddress().getPort() + "/slow";
            endpointService.create(tenantId, new EndpointService.CreateEndpointRequest(url, "slow", List.of()));
            for (int i = 0; i < 10; i++) {
                ingest("slow-" + i, "job.slow", "{\"i\":" + i + "}");
            }

            engine.start();

            long deadline = System.currentTimeMillis() + 15_000L;
            while (System.currentTimeMillis() < deadline) {
                Integer inFlightDb = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM deliveries WHERE status = 'IN_FLIGHT'", Integer.class
                );
                assertThat(inFlightDb).isLessThanOrEqualTo(2);

                Integer delivered = jdbcTemplate.queryForObject(
                        "SELECT count(*) FROM deliveries WHERE status = 'DELIVERED'", Integer.class
                );
                if (delivered != null && delivered == 10) {
                    break;
                }
                Thread.sleep(50);
            }

            assertThat(jdbcTemplate.queryForObject(
                    "SELECT count(*) FROM deliveries WHERE status = 'DELIVERED'", Integer.class)).isEqualTo(10);
            assertThat(maxInFlightObserved.get()).isLessThanOrEqualTo(2);
            // Heartbeat kept every job owned so no job was reclaimed or sent twice
            assertThat(totalCalls.get()).isEqualTo(10);
            Integer maxAttemptsUsed = jdbcTemplate.queryForObject(
                    "SELECT max(attempt_count) FROM deliveries", Integer.class
            );
            assertThat(maxAttemptsUsed).isEqualTo(1);
        } finally {
            engine.stop();
            slowServer.stop(0);
            slowExec.shutdownNow();
        }
    }

    @Test
    void attemptCountIncrementsPreSendAndExpiredExhaustedLeaseMovesDirectlyToDeadLetter() throws Exception {
        AtomicInteger attemptDuringHttp = new AtomicInteger(-1);
        AtomicInteger httpCalls = new AtomicInteger(0);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/check", exchange -> {
            httpCalls.incrementAndGet();
            Integer dbAttempt = jdbcTemplate.queryForObject("SELECT attempt_count FROM deliveries LIMIT 1", Integer.class);
            attemptDuringHttp.set(dbAttempt == null ? -1 : dbAttempt);
            byte[] resp = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        server.start();

        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/check";
            endpointService.create(tenantId, new EndpointService.CreateEndpointRequest(url, "pre-send", List.of()));
            ingest("presend-1", "test.presend", "{\"k\":1}");

            var claimed = workerRepo.claimBatch(1, "w-test", 5000L);
            assertThat(claimed).hasSize(1);
            var prep = workerRepo.prepareJob(claimed.getFirst(), 5000L);
            assertThat(prep.shouldSend()).isTrue();
            assertThat(prep.job().currentAttempt()).isEqualTo(1);

            // Attempt count already incremented in DB before HTTP call completes
            var res = httpClient.sendWebhook(
                    prep.job().url(),
                    prep.job().eventId().toString(),
                    Instant.now().getEpochSecond(),
                    prep.job().rawPayload(),
                    WebhookSigner.sign(prep.job().eventId().toString(), Instant.now().getEpochSecond(),
                            prep.job().rawPayload(), "whsec_x")
            );
            assertThat(attemptDuringHttp.get()).isEqualTo(1);
            assertThat(workerRepo.finalizeJob(prep.job(), res)).isEqualTo(WorkerJobRepository.FinalizeStatus.APPLIED);

            // Now simulate an expired IN_FLIGHT poison-pill with attempt_count >= max_attempts
            ingest("poison-1", "test.poison", "{\"k\":2}");
            UUID poisonId = jdbcTemplate.queryForObject(
                    "SELECT d.id FROM deliveries d JOIN events e ON e.id = d.event_id WHERE e.event_type = 'test.poison'",
                    UUID.class
            );
            jdbcTemplate.update("""
                    UPDATE deliveries
                    SET status = 'IN_FLIGHT',
                        attempt_count = max_attempts,
                        lease_token = gen_random_uuid(),
                        lease_expires_at = now() - interval '10 seconds'
                    WHERE id = ?
                    """, poisonId);

            int callsBefore = httpCalls.get();
            var reclaimed = workerRepo.claimBatch(1, "w-reclaim", 5000L);
            assertThat(reclaimed).hasSize(1);
            assertThat(reclaimed.getFirst().deliveryId()).isEqualTo(poisonId);
            var poisonPrep = workerRepo.prepareJob(reclaimed.getFirst(), 5000L);
            assertThat(poisonPrep.shouldSend()).isFalse();
            assertThat(httpCalls.get()).isEqualTo(callsBefore);

            Map<String, Object> row = jdbcTemplate.queryForMap(
                    "SELECT status, last_error, lease_token FROM deliveries WHERE id = ?", poisonId
            );
            assertThat(row.get("status")).isEqualTo("DEAD_LETTER");
            assertThat(row.get("last_error")).isEqualTo("Lease expired with no attempts remaining");
            assertThat(row.get("lease_token")).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void staleWorkerWithOldLeaseTokenCannotOverwriteDeliveredDelivery() throws Exception {
        var ep = endpointService.create(tenantId,
                new EndpointService.CreateEndpointRequest("http://127.0.0.1:9999/fence", "fence", List.of()));
        ingest("fence-1", "test.fence", "{\"x\":1}");

        var claim1 = workerRepo.claimBatch(1, "worker-stale", 500L).getFirst();
        var prep1 = workerRepo.prepareJob(claim1, 500L);
        assertThat(prep1.shouldSend()).isTrue();

        // Expire lease so worker-2 reclaims and completes delivery
        jdbcTemplate.update("UPDATE deliveries SET lease_expires_at = now() - interval '5 seconds' WHERE id = ?",
                claim1.deliveryId());

        var claim2 = workerRepo.claimBatch(1, "worker-new", 5000L).getFirst();
        assertThat(claim2.leaseToken()).isNotEqualTo(claim1.leaseToken());
        var prep2 = workerRepo.prepareJob(claim2, 5000L);
        assertThat(workerRepo.finalizeJob(prep2.job(), WebhookHttpClient.DeliveryHttpResult.success(200, "ok", 5)))
                .isEqualTo(WorkerJobRepository.FinalizeStatus.APPLIED);

        // Stale worker attempts to finalize with FAILURE using old lease_token -> must be ignored
        var staleOutcome = workerRepo.finalizeJob(prep1.job(),
                WebhookHttpClient.DeliveryHttpResult.failure(500, "err", "HTTP status 500", 10));
        assertThat(staleOutcome).isEqualTo(WorkerJobRepository.FinalizeStatus.STALE);

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, consecutive_failures FROM deliveries d JOIN endpoints e ON e.id = d.endpoint_id WHERE d.id = ?",
                claim1.deliveryId()
        );
        assertThat(row.get("status")).isEqualTo("DELIVERED");
        assertThat(row.get("consecutive_failures")).isEqualTo(0);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM delivery_attempts WHERE delivery_id = ?", Integer.class, claim1.deliveryId()
        )).isEqualTo(1);
    }

    @Test
    void circuitBreakerDefersWithoutBurningAttemptsRecoversCrashedProbeAndEscalatesCooldown() throws Exception {
        var ep = endpointService.create(tenantId,
                new EndpointService.CreateEndpointRequest("http://127.0.0.1:9999/cb", "cb", List.of()));
        UUID epId = ep.endpoint().id();

        // 5 consecutive failures open the circuit
        for (int i = 0; i < 5; i++) {
            ingest("cb-fail-" + i, "cb.fail", "{\"i\":" + i + "}");
            var claim = workerRepo.claimBatch(1, "w1", 5000L).getFirst();
            var prep = workerRepo.prepareJob(claim, 5000L);
            assertThat(prep.shouldSend()).isTrue();
            workerRepo.finalizeJob(prep.job(),
                    WebhookHttpClient.DeliveryHttpResult.failure(500, "boom", "HTTP status 500", 5));
        }

        Map<String, Object> open1 = jdbcTemplate.queryForMap("""
                SELECT circuit_state, circuit_open_count,
                       EXTRACT(EPOCH FROM (circuit_open_until - now())) * 1000 AS remaining_ms
                FROM endpoints WHERE id = ?
                """, epId);
        assertThat(open1.get("circuit_state")).isEqualTo("OPEN");
        assertThat(open1.get("circuit_open_count")).isEqualTo(1);
        double firstCooldownRemaining = ((Number) open1.get("remaining_ms")).doubleValue();
        assertThat(firstCooldownRemaining).isBetween(200.0, 1100.0);

        // New job while OPEN must be deferred without incrementing attempt_count and with next_attempt_at > now()
        jdbcTemplate.update("UPDATE deliveries SET next_attempt_at = now() + interval '1 hour'");
        ingest("cb-defer-1", "cb.defer", "{\"d\":1}");
        UUID deferredId = jdbcTemplate.queryForObject(
                "SELECT d.id FROM deliveries d JOIN events e ON e.id = d.event_id WHERE e.event_type = 'cb.defer'",
                UUID.class
        );
        var deferClaim = workerRepo.claimBatch(1, "w1", 5000L).stream()
                .filter(c -> c.deliveryId().equals(deferredId))
                .findFirst().orElseThrow();
        var deferPrep = workerRepo.prepareJob(deferClaim, 5000L);
        assertThat(deferPrep.shouldSend()).isFalse();

        Map<String, Object> deferredRow = jdbcTemplate.queryForMap("""
                SELECT status, attempt_count, (next_attempt_at > now()) AS in_future
                FROM deliveries WHERE id = ?
                """, deferredId);
        assertThat(deferredRow.get("status")).isEqualTo("PENDING");
        assertThat(deferredRow.get("attempt_count")).isEqualTo(0);
        assertThat(deferredRow.get("in_future")).isEqualTo(true);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT circuit_deferrals FROM endpoints WHERE id = ?", Long.class, epId
        )).isEqualTo(1L);

        // Expire circuit_open_until -> worker enters HALF_OPEN probe
        jdbcTemplate.update("""
                UPDATE endpoints SET circuit_open_until = now() - interval '1 second' WHERE id = ?
                """, epId);
        jdbcTemplate.update("UPDATE deliveries SET next_attempt_at = now() - interval '1 second' WHERE id = ?", deferredId);

        var probe1Claim = workerRepo.claimBatch(1, "w-crash", 5000L).stream()
                .filter(c -> c.deliveryId().equals(deferredId))
                .findFirst().orElseThrow();
        var probe1Prep = workerRepo.prepareJob(probe1Claim, 5000L);
        assertThat(probe1Prep.shouldSend()).isTrue();
        assertThat(probe1Prep.job().isHalfOpenProbe()).isTrue();

        // Simulate crashed HALF_OPEN probe (probe expiry passes and delivery lease expires)
        jdbcTemplate.update("""
                UPDATE endpoints SET half_open_probe_expires_at = now() - interval '1 second' WHERE id = ?
                """, epId);
        jdbcTemplate.update("UPDATE deliveries SET lease_expires_at = now() - interval '1 second' WHERE id = ?", deferredId);

        var probe2Claim = workerRepo.claimBatch(1, "w-takeover", 5000L).stream()
                .filter(c -> c.deliveryId().equals(deferredId))
                .findFirst().orElseThrow();
        var probe2Prep = workerRepo.prepareJob(probe2Claim, 5000L);
        assertThat(probe2Prep.shouldSend()).isTrue();
        assertThat(probe2Prep.job().isHalfOpenProbe()).isTrue();

        // Probe fails -> re-opens circuit with circuit_open_count = 2 and strictly longer cooldown (2000ms vs 1000ms)
        workerRepo.finalizeJob(probe2Prep.job(),
                WebhookHttpClient.DeliveryHttpResult.failure(503, "still down", "HTTP status 503", 5));

        Map<String, Object> open2 = jdbcTemplate.queryForMap("""
                SELECT circuit_state, circuit_open_count,
                       EXTRACT(EPOCH FROM (circuit_open_until - now())) * 1000 AS remaining_ms
                FROM endpoints WHERE id = ?
                """, epId);
        assertThat(open2.get("circuit_state")).isEqualTo("OPEN");
        assertThat(open2.get("circuit_open_count")).isEqualTo(2);
        double secondCooldownRemaining = ((Number) open2.get("remaining_ms")).doubleValue();
        assertThat(secondCooldownRemaining).isGreaterThan(1200.0);

        // Expire cooldown again -> successful HALF_OPEN probe closes circuit and resets counters
        jdbcTemplate.update("""
                UPDATE endpoints SET circuit_open_until = now() - interval '1 second' WHERE id = ?
                """, epId);
        jdbcTemplate.update("UPDATE deliveries SET next_attempt_at = now() - interval '1 second' WHERE id = ?", deferredId);

        var probe3Claim = workerRepo.claimBatch(1, "w-recover", 5000L).stream()
                .filter(c -> c.deliveryId().equals(deferredId))
                .findFirst().orElseThrow();
        var probe3Prep = workerRepo.prepareJob(probe3Claim, 5000L);
        assertThat(probe3Prep.job().isHalfOpenProbe()).isTrue();
        workerRepo.finalizeJob(probe3Prep.job(),
                WebhookHttpClient.DeliveryHttpResult.success(200, "recovered", 5));

        Map<String, Object> closed = jdbcTemplate.queryForMap("""
                SELECT circuit_state, consecutive_failures, circuit_open_count,
                       circuit_open_until, half_open_probe_token, half_open_probe_expires_at
                FROM endpoints WHERE id = ?
                """, epId);
        assertThat(closed.get("circuit_state")).isEqualTo("CLOSED");
        assertThat(closed.get("consecutive_failures")).isEqualTo(0);
        assertThat(closed.get("circuit_open_count")).isEqualTo(0);
        assertThat(closed.get("circuit_open_until")).isNull();
        assertThat(closed.get("half_open_probe_token")).isNull();
        assertThat(closed.get("half_open_probe_expires_at")).isNull();
    }

    @Test
    void retryDlqAndReplayPreserveFullHistoryAndReceiverVerifiesSignatureAndDedupes() throws Exception {
        String receiverUrl = "http://127.0.0.1:" + port + "/receiver/webhook";
        var created = endpointService.create(tenantId,
                new EndpointService.CreateEndpointRequest(receiverUrl, "demo-rx", List.of()));
        String endpointSecret = created.secret();

        // Reset demo receiver and configure signing secret + FAIL mode
        postReceiverMode("FAIL", endpointSecret);
        ingest("retry-1", "payment.failed", "{\"amount\":99}");
        UUID deliveryId = jdbcTemplate.queryForObject("SELECT id FROM deliveries LIMIT 1", UUID.class);

        // Exhaust all 5 attempts
        for (int attempt = 1; attempt <= 5; attempt++) {
            jdbcTemplate.update("UPDATE deliveries SET next_attempt_at = now() - interval '1 second' WHERE id = ?", deliveryId);
            var claim = workerRepo.claimBatch(1, "w-retry", 5000L).getFirst();
            var prep = workerRepo.prepareJob(claim, 5000L);
            assertThat(prep.job().currentAttempt()).isEqualTo(attempt);

            String secret = encryptionService.decrypt(prep.job().endpointId(), prep.job().encryptedSecret(), prep.job().secretIv());
            long ts = Instant.now().getEpochSecond();
            var httpRes = httpClient.sendWebhook(prep.job().url(), prep.job().eventId().toString(), ts,
                    prep.job().rawPayload(), WebhookSigner.sign(prep.job().eventId().toString(), ts, prep.job().rawPayload(), secret));
            assertThat(httpRes.httpStatus()).isEqualTo(500);
            workerRepo.finalizeJob(prep.job(), httpRes);

            if (attempt < 5) {
                long expectedCapMs = Math.min(200L, 50L * (1L << (attempt - 1)));
                Map<String, Object> pending = jdbcTemplate.queryForMap("""
                        SELECT status,
                               EXTRACT(EPOCH FROM (next_attempt_at - updated_at)) * 1000.0 AS backoff_ms
                        FROM deliveries
                        WHERE id = ?
                        """, deliveryId);
                assertThat(pending.get("status")).isEqualTo("PENDING");
                double backoffMs = ((Number) pending.get("backoff_ms")).doubleValue();
                assertThat(backoffMs).isGreaterThan(0.0).isLessThanOrEqualTo(expectedCapMs + 1.0);
            }
        }

        assertThat(deliveryService.get(tenantId, deliveryId).delivery().status()).isEqualTo("DEAD_LETTER");
        assertThat(deliveryService.get(tenantId, deliveryId).attempts()).hasSize(5);

        // Switch receiver to SUCCEED, reset circuit for immediate replay test, replay delivery
        postReceiverMode("SUCCEED", endpointSecret);
        jdbcTemplate.update("UPDATE endpoints SET circuit_state = 'CLOSED', circuit_open_until = NULL");
        deliveryService.replay(tenantId, deliveryId);

        var replayClaim = workerRepo.claimBatch(1, "w-replay", 5000L).getFirst();
        var replayPrep = workerRepo.prepareJob(replayClaim, 5000L);
        String secret = encryptionService.decrypt(replayPrep.job().endpointId(), replayPrep.job().encryptedSecret(), replayPrep.job().secretIv());
        long ts = Instant.now().getEpochSecond();
        String sig = WebhookSigner.sign(replayPrep.job().eventId().toString(), ts, replayPrep.job().rawPayload(), secret);
        var okRes = httpClient.sendWebhook(replayPrep.job().url(), replayPrep.job().eventId().toString(), ts,
                replayPrep.job().rawPayload(), sig);
        assertThat(okRes.httpStatus()).isEqualTo(200);
        workerRepo.finalizeJob(replayPrep.job(), okRes);

        var detail = deliveryService.get(tenantId, deliveryId);
        assertThat(detail.delivery().status()).isEqualTo("DELIVERED");
        // Full attempt history preserved (5 failed + 1 succeeded)
        assertThat(detail.attempts()).hasSize(6);
        assertThat(detail.attempts().getLast().httpStatus()).isEqualTo(200);

        // Receiver deduplicates repeated event_id and rejects tampered signature / expired timestamp
        var dupRes = httpClient.sendWebhook(receiverUrl, replayPrep.job().eventId().toString(), ts,
                replayPrep.job().rawPayload(), sig);
        assertThat(dupRes.httpStatus()).isEqualTo(200);
        assertThat(objectMapper.readTree(dupRes.responseSnippet()).get("duplicate").asBoolean()).isTrue();

        var badSig = httpClient.sendWebhook(receiverUrl, "evt-bad", ts, "{\"a\":1}", "v1=deadbeef");
        assertThat(badSig.httpStatus()).isEqualTo(401);

        long oldTs = Instant.now().getEpochSecond() - 600;
        var expired = httpClient.sendWebhook(receiverUrl, "evt-old", oldTs, "{\"a\":1}",
                WebhookSigner.sign("evt-old", oldTs, "{\"a\":1}", endpointSecret));
        assertThat(expired.httpStatus()).isEqualTo(401);
    }

    private void ingest(String idemKey, String eventType, String payloadJson) throws Exception {
        eventService.ingestEvent(tenantId, idemKey, eventType, objectMapper.readTree(payloadJson));
    }

    private void postReceiverMode(String mode, String secret) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> resp = rest.postForEntity(
                "http://localhost:" + port + "/receiver/mode",
                new HttpEntity<>(Map.of("mode", mode, "signing_secret", secret), headers),
                String.class
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private WorkerEngine buildWorkerEngine(int concurrency, long leaseMillis, long pollMs) {
        AppProperties custom = new AppProperties();
        custom.getWorker().setConcurrency(concurrency);
        custom.getWorker().setLeaseMillis(leaseMillis);
        custom.getWorker().setPollIntervalMs(pollMs);
        return new WorkerEngine(workerRepo, encryptionService, httpClient, custom);
    }
}
