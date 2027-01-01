package io.queueforge.worker;

import io.queueforge.config.AppProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@Repository
public class WorkerJobRepository {

    private final JdbcTemplate jdbcTemplate;
    private final AppProperties.Worker workerProps;

    public WorkerJobRepository(JdbcTemplate jdbcTemplate, AppProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.workerProps = properties.getWorker();
    }

    @Transactional
    public List<ClaimedJob> claimBatch(int limit, String workerId, long leaseMs) {
        if (limit <= 0) {
            return List.of();
        }
        return jdbcTemplate.query("""
                WITH candidates AS (
                    SELECT id
                    FROM deliveries
                    WHERE (status = 'PENDING' AND next_attempt_at <= now())
                       OR (status = 'IN_FLIGHT' AND lease_expires_at <= now())
                    ORDER BY next_attempt_at ASC
                    FOR UPDATE SKIP LOCKED
                    LIMIT ?
                )
                UPDATE deliveries d
                SET status = 'IN_FLIGHT',
                    lease_token = gen_random_uuid(),
                    worker_id = ?,
                    lease_expires_at = now() + (? * interval '1 millisecond'),
                    updated_at = now()
                FROM candidates c
                WHERE d.id = c.id
                RETURNING d.id, d.event_id, d.endpoint_id, d.lease_token
                """, (rs, rowNum) -> new ClaimedJob(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("endpoint_id", UUID.class),
                rs.getObject("lease_token", UUID.class)
        ), limit, workerId, leaseMs);
    }

    public int renewDeliveryLease(UUID deliveryId, UUID leaseToken, long leaseMs) {
        return jdbcTemplate.update("""
                UPDATE deliveries
                SET lease_expires_at = now() + (? * interval '1 millisecond'),
                    updated_at = now()
                WHERE id = ? AND lease_token = ? AND status = 'IN_FLIGHT'
                """, leaseMs, deliveryId, leaseToken);
    }

    public int renewHalfOpenProbe(UUID endpointId, UUID probeToken, long leaseMs) {
        return jdbcTemplate.update("""
                UPDATE endpoints
                SET half_open_probe_expires_at = now() + (? * interval '1 millisecond'),
                    updated_at = now()
                WHERE id = ? AND half_open_probe_token = ? AND circuit_state = 'HALF_OPEN'
                """, leaseMs, endpointId, probeToken);
    }

    @Transactional
    public PrepareResult prepareJob(ClaimedJob claimed, long leaseMs) {
        // Global lock order: endpoints FIRST, then deliveries.
        List<EndpointRow> endpointRows = jdbcTemplate.query("""
                SELECT id, url, encrypted_secret, secret_iv, active,
                       circuit_state, consecutive_failures, circuit_open_count,
                       circuit_open_until, half_open_probe_token, half_open_probe_expires_at,
                       (circuit_open_until IS NOT NULL AND circuit_open_until > now()) AS open_active,
                       (half_open_probe_expires_at IS NOT NULL AND half_open_probe_expires_at > now()) AS probe_active
                FROM endpoints
                WHERE id = ?
                FOR UPDATE
                """, (rs, rowNum) -> new EndpointRow(
                rs.getObject("id", UUID.class),
                rs.getString("url"),
                rs.getBytes("encrypted_secret"),
                rs.getBytes("secret_iv"),
                rs.getBoolean("active"),
                rs.getString("circuit_state"),
                rs.getInt("consecutive_failures"),
                rs.getInt("circuit_open_count"),
                toInstant(rs.getTimestamp("circuit_open_until")),
                rs.getObject("half_open_probe_token", UUID.class),
                toInstant(rs.getTimestamp("half_open_probe_expires_at")),
                rs.getBoolean("open_active"),
                rs.getBoolean("probe_active")
        ), claimed.endpointId());

        if (endpointRows.isEmpty()) {
            return PrepareResult.stop();
        }
        EndpointRow endpoint = endpointRows.getFirst();

        List<DeliveryLockRow> deliveryRows = jdbcTemplate.query("""
                SELECT id, event_id, endpoint_id, attempt_count, max_attempts
                FROM deliveries
                WHERE id = ? AND lease_token = ? AND status = 'IN_FLIGHT'
                FOR UPDATE
                """, (rs, rowNum) -> new DeliveryLockRow(
                rs.getObject("id", UUID.class),
                rs.getObject("event_id", UUID.class),
                rs.getObject("endpoint_id", UUID.class),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts")
        ), claimed.deliveryId(), claimed.leaseToken());

        if (deliveryRows.isEmpty()) {
            return PrepareResult.stop();
        }
        DeliveryLockRow delivery = deliveryRows.getFirst();

        // 1. Deactivated endpoint
        if (!endpoint.active()) {
            markDeadLetter(delivery.id(), claimed.leaseToken(), "Endpoint deactivated");
            return PrepareResult.stop();
        }

        // 2. Poison-pill / exhausted expired lease
        if (delivery.attemptCount() >= delivery.maxAttempts()) {
            markDeadLetter(delivery.id(), claimed.leaseToken(), "Lease expired with no attempts remaining");
            return PrepareResult.stop();
        }

        // 3. Circuit breaker check
        boolean isHalfOpenProbe = false;
        if ("OPEN".equals(endpoint.circuitState())) {
            if (endpoint.openActive()) {
                deferForCircuit(delivery.id(), claimed.leaseToken(), endpoint.id(), true);
                return PrepareResult.stop();
            }
            jdbcTemplate.update("""
                    UPDATE endpoints
                    SET circuit_state = 'HALF_OPEN',
                        half_open_probe_token = ?,
                        half_open_probe_expires_at = now() + (? * interval '1 millisecond'),
                        updated_at = now()
                    WHERE id = ?
                    """, claimed.leaseToken(), leaseMs, endpoint.id());
            isHalfOpenProbe = true;
        } else if ("HALF_OPEN".equals(endpoint.circuitState())) {
            if (endpoint.probeActive()) {
                deferForCircuit(delivery.id(), claimed.leaseToken(), endpoint.id(), false);
                return PrepareResult.stop();
            }
            jdbcTemplate.update("""
                    UPDATE endpoints
                    SET half_open_probe_token = ?,
                        half_open_probe_expires_at = now() + (? * interval '1 millisecond'),
                        updated_at = now()
                    WHERE id = ?
                    """, claimed.leaseToken(), leaseMs, endpoint.id());
            isHalfOpenProbe = true;
        }

        // 4. Count attempt BEFORE sending outbound HTTP
        Integer currentAttempt = jdbcTemplate.queryForObject("""
                UPDATE deliveries
                SET attempt_count = attempt_count + 1,
                    updated_at = now()
                WHERE id = ? AND lease_token = ?
                RETURNING attempt_count
                """, Integer.class, delivery.id(), claimed.leaseToken());

        if (currentAttempt == null) {
            return PrepareResult.stop();
        }

        String rawPayload = jdbcTemplate.queryForObject(
                "SELECT raw_payload FROM events WHERE id = ?",
                String.class,
                delivery.eventId()
        );

        return PrepareResult.ready(new PreparedJob(
                delivery.id(),
                delivery.eventId(),
                endpoint.id(),
                claimed.leaseToken(),
                endpoint.url(),
                endpoint.encryptedSecret(),
                endpoint.secretIv(),
                rawPayload == null ? "{}" : rawPayload,
                currentAttempt,
                delivery.maxAttempts(),
                isHalfOpenProbe
        ));
    }

    @Transactional
    public FinalizeStatus finalizeJob(PreparedJob job, WebhookHttpClient.DeliveryHttpResult result) {
        // Global lock order: endpoints FIRST, then deliveries.
        List<EndpointCircuitState> epRows = jdbcTemplate.query("""
                SELECT active, circuit_state, consecutive_failures, circuit_open_count, half_open_probe_token
                FROM endpoints
                WHERE id = ?
                FOR UPDATE
                """, (rs, rowNum) -> new EndpointCircuitState(
                rs.getBoolean("active"),
                rs.getString("circuit_state"),
                rs.getInt("consecutive_failures"),
                rs.getInt("circuit_open_count"),
                rs.getObject("half_open_probe_token", UUID.class)
        ), job.endpointId());

        if (epRows.isEmpty()) {
            return FinalizeStatus.STALE;
        }
        EndpointCircuitState endpoint = epRows.getFirst();

        // Fencing check strictly guarded by lease_token before touching attempts or circuit state.
        List<UUID> lockedDelivery = jdbcTemplate.queryForList("""
                SELECT id FROM deliveries
                WHERE id = ? AND lease_token = ? AND status = 'IN_FLIGHT'
                FOR UPDATE
                """, UUID.class, job.deliveryId(), job.leaseToken());

        if (lockedDelivery.isEmpty()) {
            return FinalizeStatus.STALE;
        }

        jdbcTemplate.update("""
                INSERT INTO delivery_attempts (
                    id, delivery_id, attempt_number, lease_token,
                    http_status, response_snippet, error_message, latency_ms, attempted_at
                ) VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, ?, ?, now())
                """,
                job.deliveryId(),
                job.currentAttempt(),
                job.leaseToken(),
                result.httpStatus(),
                result.responseSnippet(),
                result.errorMessage(),
                result.latencyMs()
        );

        switch (result.outcome()) {
            case SUCCESS -> {
                jdbcTemplate.update("""
                        UPDATE deliveries
                        SET status = 'DELIVERED',
                            last_error = NULL,
                            lease_token = NULL,
                            lease_expires_at = NULL,
                            worker_id = NULL,
                            updated_at = now()
                        WHERE id = ? AND lease_token = ?
                        """, job.deliveryId(), job.leaseToken());

                jdbcTemplate.update("""
                        UPDATE endpoints
                        SET circuit_state = 'CLOSED',
                            consecutive_failures = 0,
                            circuit_open_count = 0,
                            circuit_open_until = NULL,
                            half_open_probe_token = NULL,
                            half_open_probe_expires_at = NULL,
                            updated_at = now()
                        WHERE id = ?
                        """, job.endpointId());
            }
            case SSRF_BLOCKED -> {
                markDeadLetter(job.deliveryId(), job.leaseToken(), "Blocked by SSRF policy");
            }
            case FAILURE -> {
                String errorMsg = result.errorMessage() == null ? "Delivery failed" : result.errorMessage();
                if (!endpoint.active()) {
                    markDeadLetter(job.deliveryId(), job.leaseToken(), "Endpoint deactivated");
                } else if (job.currentAttempt() >= job.maxAttempts()) {
                    markDeadLetter(job.deliveryId(), job.leaseToken(), truncate(errorMsg, 500));
                } else {
                    long delayMs = computeFullJitterBackoffMs(job.currentAttempt());
                    jdbcTemplate.update("""
                            UPDATE deliveries
                            SET status = 'PENDING',
                                next_attempt_at = now() + (? * interval '1 millisecond'),
                                last_error = ?,
                                lease_token = NULL,
                                lease_expires_at = NULL,
                                worker_id = NULL,
                                updated_at = now()
                            WHERE id = ? AND lease_token = ?
                            """, delayMs, truncate(errorMsg, 500), job.deliveryId(), job.leaseToken());
                }

                updateCircuitOnFailure(job.endpointId(), job.leaseToken(), endpoint);
            }
        }

        return FinalizeStatus.APPLIED;
    }

    private void updateCircuitOnFailure(UUID endpointId, UUID leaseToken, EndpointCircuitState endpoint) {
        var circuit = workerProps.getCircuit();
        if ("HALF_OPEN".equals(endpoint.circuitState())
                && Objects.equals(endpoint.halfOpenProbeToken(), leaseToken)) {
            int newOpenCount = endpoint.circuitOpenCount() + 1;
            long cooldownMs = computeCooldownMs(newOpenCount, circuit.getBaseCooldownMs(), circuit.getMaxCooldownMs());
            jdbcTemplate.update("""
                    UPDATE endpoints
                    SET circuit_state = 'OPEN',
                        circuit_open_count = ?,
                        circuit_open_until = now() + (? * interval '1 millisecond'),
                        half_open_probe_token = NULL,
                        half_open_probe_expires_at = NULL,
                        updated_at = now()
                    WHERE id = ?
                    """, newOpenCount, cooldownMs, endpointId);
        } else if ("CLOSED".equals(endpoint.circuitState())) {
            int newFailures = endpoint.consecutiveFailures() + 1;
            if (newFailures >= circuit.getFailureThreshold()) {
                int newOpenCount = endpoint.circuitOpenCount() + 1;
                long cooldownMs = computeCooldownMs(newOpenCount, circuit.getBaseCooldownMs(), circuit.getMaxCooldownMs());
                jdbcTemplate.update("""
                        UPDATE endpoints
                        SET circuit_state = 'OPEN',
                            consecutive_failures = ?,
                            circuit_open_count = ?,
                            circuit_open_until = now() + (? * interval '1 millisecond'),
                            updated_at = now()
                        WHERE id = ?
                        """, newFailures, newOpenCount, cooldownMs, endpointId);
            } else {
                jdbcTemplate.update("""
                        UPDATE endpoints
                        SET consecutive_failures = ?,
                            updated_at = now()
                        WHERE id = ?
                        """, newFailures, endpointId);
            }
        }
    }

    private void deferForCircuit(UUID deliveryId, UUID leaseToken, UUID endpointId, boolean useOpenUntil) {
        long jitterMs = ThreadLocalRandom.current().nextLong(100L, 1001L);
        if (useOpenUntil) {
            jdbcTemplate.update("""
                    UPDATE deliveries d
                    SET status = 'PENDING',
                        next_attempt_at = GREATEST(
                            COALESCE((SELECT e.circuit_open_until FROM endpoints e WHERE e.id = ?), now()),
                            now()
                        ) + (? * interval '1 millisecond'),
                        lease_token = NULL,
                        lease_expires_at = NULL,
                        worker_id = NULL,
                        updated_at = now()
                    WHERE d.id = ? AND d.lease_token = ?
                    """, endpointId, jitterMs, deliveryId, leaseToken);
        } else {
            jdbcTemplate.update("""
                    UPDATE deliveries d
                    SET status = 'PENDING',
                        next_attempt_at = GREATEST(
                            COALESCE((SELECT e.half_open_probe_expires_at FROM endpoints e WHERE e.id = ?), now()),
                            now()
                        ) + (? * interval '1 millisecond'),
                        lease_token = NULL,
                        lease_expires_at = NULL,
                        worker_id = NULL,
                        updated_at = now()
                    WHERE d.id = ? AND d.lease_token = ?
                    """, endpointId, jitterMs, deliveryId, leaseToken);
        }

        jdbcTemplate.update("""
                UPDATE endpoints
                SET circuit_deferrals = circuit_deferrals + 1,
                    updated_at = now()
                WHERE id = ?
                """, endpointId);
    }

    private void markDeadLetter(UUID deliveryId, UUID leaseToken, String reason) {
        jdbcTemplate.update("""
                UPDATE deliveries
                SET status = 'DEAD_LETTER',
                    last_error = ?,
                    lease_token = NULL,
                    lease_expires_at = NULL,
                    worker_id = NULL,
                    updated_at = now()
                WHERE id = ? AND lease_token = ?
                """, reason, deliveryId, leaseToken);
    }

    private long computeFullJitterBackoffMs(int attemptNumber) {
        long base = Math.max(1L, workerProps.getBaseRetryDelayMs());
        long max = Math.max(base, workerProps.getMaxRetryDelayMs());
        long exp = Math.min(Math.max(0, attemptNumber - 1), 20);
        long cap = Math.min(max, saturatingShift(base, exp));
        return ThreadLocalRandom.current().nextLong(1L, cap + 1L);
    }

    static long computeCooldownMs(int openCount, long baseCooldownMs, long maxCooldownMs) {
        long base = Math.max(1L, baseCooldownMs);
        long max = Math.max(base, maxCooldownMs);
        long exp = Math.min(Math.max(0, openCount - 1), 20);
        return Math.min(max, saturatingShift(base, exp));
    }

    private static long saturatingShift(long value, long shift) {
        long result = value;
        for (int i = 0; i < shift; i++) {
            if (result > Long.MAX_VALUE / 2) {
                return Long.MAX_VALUE;
            }
            result <<= 1;
        }
        return result;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    public record ClaimedJob(UUID deliveryId, UUID eventId, UUID endpointId, UUID leaseToken) {
    }

    public record PreparedJob(
            UUID deliveryId,
            UUID eventId,
            UUID endpointId,
            UUID leaseToken,
            String url,
            byte[] encryptedSecret,
            byte[] secretIv,
            String rawPayload,
            int currentAttempt,
            int maxAttempts,
            boolean isHalfOpenProbe
    ) {
    }

    public record PrepareResult(boolean shouldSend, PreparedJob job) {
        static PrepareResult stop() {
            return new PrepareResult(false, null);
        }

        static PrepareResult ready(PreparedJob job) {
            return new PrepareResult(true, job);
        }
    }

    public enum FinalizeStatus {
        APPLIED,
        STALE
    }

    private record EndpointRow(
            UUID id,
            String url,
            byte[] encryptedSecret,
            byte[] secretIv,
            boolean active,
            String circuitState,
            int consecutiveFailures,
            int circuitOpenCount,
            Instant circuitOpenUntil,
            UUID halfOpenProbeToken,
            Instant halfOpenProbeExpiresAt,
            boolean openActive,
            boolean probeActive
    ) {
    }

    private record DeliveryLockRow(UUID id, UUID eventId, UUID endpointId, int attemptCount, int maxAttempts) {
    }

    private record EndpointCircuitState(
            boolean active,
            String circuitState,
            int consecutiveFailures,
            int circuitOpenCount,
            UUID halfOpenProbeToken
    ) {
    }
}
