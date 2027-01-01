package io.queueforge.config;

import io.queueforge.service.ApiKeyService;
import io.queueforge.service.EndpointService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/**
 * Seeds realistic sample data strictly when the dev profile is active (without test/prod)
 * and --app.dev.seed-sample-data=true is explicitly passed. Idempotent on non-empty DBs.
 */
@Component
@Profile("dev")
@ConditionalOnProperty(name = "app.dev.seed-sample-data", havingValue = "true")
public class DevSampleDataSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DevSampleDataSeeder.class);

    private final Environment environment;
    private final JdbcTemplate jdbcTemplate;
    private final ApiKeyService apiKeyService;
    private final EndpointService endpointService;

    public DevSampleDataSeeder(
            Environment environment,
            JdbcTemplate jdbcTemplate,
            ApiKeyService apiKeyService,
            EndpointService endpointService
    ) {
        this.environment = environment;
        this.jdbcTemplate = jdbcTemplate;
        this.apiKeyService = apiKeyService;
        this.endpointService = endpointService;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (environment.acceptsProfiles(Profiles.of("test", "prod"))) {
            return;
        }
        Integer existing = jdbcTemplate.queryForObject("SELECT count(*) FROM api_keys", Integer.class);
        if (existing != null && existing > 0) {
            return;
        }

        var ordersKey = apiKeyService.createApiKey("Orders Service");
        var billingKey = apiKeyService.createApiKey("Billing Service");
        var notifyKey = apiKeyService.createApiKey("Notifications");

        UUID epOrders = endpointService.create(ordersKey.id(),
                new EndpointService.CreateEndpointRequest(
                        "http://127.0.0.1:8080/receiver/webhook",
                        "Primary orders webhook",
                        List.of("order.created", "order.shipped", "order.cancelled")
                )).endpoint().id();

        UUID epBilling = endpointService.create(billingKey.id(),
                new EndpointService.CreateEndpointRequest(
                        "http://127.0.0.1:8080/receiver/webhook?ep=billing",
                        "Invoice ledger sync",
                        List.of("invoice.paid", "invoice.overdue")
                )).endpoint().id();

        UUID epNotify = endpointService.create(notifyKey.id(),
                new EndpointService.CreateEndpointRequest(
                        "http://127.0.0.1:8080/receiver/webhook?ep=notify",
                        "Email dispatch gateway",
                        List.of("email.queued")
                )).endpoint().id();

        UUID epLegacy = endpointService.create(billingKey.id(),
                new EndpointService.CreateEndpointRequest(
                        "http://127.0.0.1:8080/receiver/webhook?ep=legacy",
                        "Retired billing callback",
                        List.of("billing.legacy")
                )).endpoint().id();

        // Set realistic circuit breaker states (CLOSED, OPEN with deferrals, HALF_OPEN, INACTIVE)
        jdbcTemplate.update("""
                UPDATE endpoints
                SET circuit_state = 'OPEN',
                    consecutive_failures = 5,
                    circuit_open_count = 2,
                    circuit_open_until = now() + interval '4 minutes',
                    circuit_deferrals = 19
                WHERE id = ?
                """, epBilling);

        jdbcTemplate.update("""
                UPDATE endpoints
                SET circuit_state = 'HALF_OPEN',
                    consecutive_failures = 5,
                    circuit_open_count = 1,
                    half_open_probe_token = gen_random_uuid(),
                    half_open_probe_expires_at = now() + interval '25 seconds',
                    circuit_deferrals = 6
                WHERE id = ?
                """, epNotify);

        jdbcTemplate.update("""
                UPDATE endpoints
                SET active = false, deactivated_at = now() - interval '2 hours'
                WHERE id = ?
                """, epLegacy);

        // 50 realistic messages: 33 DELIVERED, 7 PENDING, 2 IN_FLIGHT, 8 DEAD_LETTER
        int seq = 1;
        for (int i = 0; i < 24; i++, seq++) {
            String type = (i % 3 == 0) ? "order.shipped" : (i % 5 == 0 ? "order.cancelled" : "order.created");
            String payload = "{\"order_id\":\"ord_" + (2000 + seq) + "\",\"total_cents\":" + (1500 + i * 275) + "}";
            boolean retried = (i % 6 == 0);
            insertSeededDelivery(ordersKey.id(), epOrders, type, payload, "DELIVERED",
                    retried ? 2 : 1, null, null, null, i * 2 + 1, retried ? 500 : 200);
        }

        for (int i = 0; i < 9; i++, seq++) {
            String payload = "{\"template\":\"welcome\",\"recipient\":\"demo-" + seq + "@example.test\"}";
            insertSeededDelivery(notifyKey.id(), epNotify, "email.queued", payload, "DELIVERED",
                    1, null, null, null, 45 + i * 3, 200);
        }

        for (int i = 0; i < 5; i++, seq++) {
            String payload = "{\"invoice_id\":\"inv_" + (4100 + seq) + "\",\"amount_cents\":" + (4900 + i * 1200) + "}";
            insertSeededDelivery(billingKey.id(), epBilling, "invoice.paid", payload, "PENDING",
                    0, "Deferred while circuit OPEN", null, null, 6 + i, null);
        }

        for (int i = 0; i < 2; i++, seq++) {
            String payload = "{\"template\":\"receipt\",\"recipient\":\"user-" + seq + "@example.test\"}";
            insertSeededDelivery(notifyKey.id(), epNotify, "email.queued", payload, "PENDING",
                    1, "HTTP status 503", null, null, 3 + i, 503);
        }

        for (int i = 0; i < 2; i++, seq++) {
            String payload = "{\"order_id\":\"ord_" + (3000 + seq) + "\",\"priority\":\"high\"}";
            insertSeededDelivery(ordersKey.id(), epOrders, "order.created", payload, "IN_FLIGHT",
                    1, null, "worker-demo-" + (i + 1), UUID.randomUUID(), 1, null);
        }

        for (int i = 0; i < 6; i++, seq++) {
            String type = (i % 2 == 0) ? "invoice.paid" : "invoice.overdue";
            String payload = "{\"invoice_id\":\"inv_" + (5100 + seq) + "\",\"amount_cents\":" + (8900 + i * 750) + "}";
            String err = (i % 2 == 0) ? "HTTP status 500" : "SocketTimeoutException: timeout";
            int code = (i % 2 == 0) ? 500 : -1;
            insertSeededDelivery(billingKey.id(), epBilling, type, payload, "DEAD_LETTER",
                    5, err, null, null, 15 + i * 4, code);
        }

        for (int i = 0; i < 2; i++, seq++) {
            String payload = "{\"legacy_ref\":\"leg_" + seq + "\"}";
            insertSeededDelivery(billingKey.id(), epLegacy, "billing.legacy", payload, "DEAD_LETTER",
                    0, "Endpoint deactivated", null, null, 120 + i * 10, null);
        }

        log.info("Seeded 50 dev demo messages across 3 API keys (dev profile only).");
    }

    private void insertSeededDelivery(
            UUID apiKeyId,
            UUID endpointId,
            String eventType,
            String payload,
            String status,
            int attemptCount,
            String lastError,
            String workerId,
            UUID leaseToken,
            int minutesAgo,
            Integer lastCode
    ) {
        UUID eventId = UUID.randomUUID();
        UUID deliveryId = UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO events (id, api_key_id, event_type, payload, raw_payload, created_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), ?, now() - (? * interval '1 minute'))
                """, eventId, apiKeyId, eventType, payload, payload, minutesAgo);

        if ("PENDING".equals(status)) {
            jdbcTemplate.update("""
                    INSERT INTO deliveries (
                        id, api_key_id, event_id, endpoint_id, status, attempt_count, max_attempts,
                        next_attempt_at, lease_token, lease_expires_at, worker_id, last_error, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 5, now() + interval '2 minutes', NULL, NULL, NULL, ?,
                              now() - (? * interval '1 minute'), now() - (? * interval '1 minute'))
                    """, deliveryId, apiKeyId, eventId, endpointId, status, attemptCount,
                    lastError, minutesAgo, minutesAgo);
        } else if ("IN_FLIGHT".equals(status)) {
            jdbcTemplate.update("""
                    INSERT INTO deliveries (
                        id, api_key_id, event_id, endpoint_id, status, attempt_count, max_attempts,
                        next_attempt_at, lease_token, lease_expires_at, worker_id, last_error, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 5, now() - (? * interval '1 minute'), ?, now() + interval '25 seconds', ?, ?,
                              now() - (? * interval '1 minute'), now() - (? * interval '1 minute'))
                    """, deliveryId, apiKeyId, eventId, endpointId, status, attemptCount,
                    minutesAgo, leaseToken, workerId, lastError, minutesAgo, minutesAgo);
        } else {
            jdbcTemplate.update("""
                    INSERT INTO deliveries (
                        id, api_key_id, event_id, endpoint_id, status, attempt_count, max_attempts,
                        next_attempt_at, lease_token, lease_expires_at, worker_id, last_error, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, 5, now() - (? * interval '1 minute'), NULL, NULL, NULL, ?,
                              now() - (? * interval '1 minute'), now() - (? * interval '1 minute'))
                    """, deliveryId, apiKeyId, eventId, endpointId, status, attemptCount,
                    minutesAgo, lastError, minutesAgo, minutesAgo);
        }

        if (attemptCount <= 0 || "IN_FLIGHT".equals(status)) {
            return;
        }
        for (int a = 1; a <= attemptCount; a++) {
            boolean isFinal = (a == attemptCount);
            Integer httpStatus;
            String errMsg;
            String snippet;
            int latency;

            if (isFinal && "DELIVERED".equals(status)) {
                httpStatus = 200;
                errMsg = null;
                snippet = "{\"status\":\"received\",\"duplicate\":false}";
                latency = 18 + (a * 11) + (minutesAgo % 35);
            } else if (lastCode != null && lastCode == -1) {
                httpStatus = null;
                errMsg = "SocketTimeoutException: timeout";
                snippet = "";
                latency = 10002;
            } else {
                httpStatus = (lastCode != null && lastCode >= 400) ? lastCode : (a % 2 == 0 ? 503 : 500);
                errMsg = "HTTP status " + httpStatus;
                snippet = "{\"error\":\"upstream unavailable\"}";
                latency = 42 + a * 24 + (minutesAgo % 40);
            }

            int attMinutesAgo = Math.max(0, minutesAgo - (a - 1));
            jdbcTemplate.update("""
                    INSERT INTO delivery_attempts (
                        id, delivery_id, attempt_number, lease_token,
                        http_status, response_snippet, error_message, latency_ms, attempted_at
                    ) VALUES (gen_random_uuid(), ?, ?, gen_random_uuid(), ?, ?, ?, ?, now() - (? * interval '1 minute'))
                    """, deliveryId, a, httpStatus, snippet, errMsg, latency, attMinutesAgo);
        }
    }
}
