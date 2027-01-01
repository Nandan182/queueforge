package io.queueforge.service;

import io.queueforge.api.ApiExceptions.BadRequestException;
import io.queueforge.api.ApiExceptions.ConflictException;
import io.queueforge.api.ApiExceptions.NotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
public class DeliveryService {

    private static final Set<String> VALID_STATUSES = Set.of("PENDING", "IN_FLIGHT", "DELIVERED", "DEAD_LETTER");

    private static final RowMapper<DeliverySummary> SUMMARY_MAPPER = (rs, rowNum) -> new DeliverySummary(
            rs.getObject("id", UUID.class),
            rs.getObject("event_id", UUID.class),
            rs.getObject("endpoint_id", UUID.class),
            rs.getString("status"),
            rs.getInt("attempt_count"),
            rs.getInt("max_attempts"),
            toInstant(rs.getTimestamp("next_attempt_at")),
            rs.getObject("lease_token", UUID.class),
            toInstant(rs.getTimestamp("lease_expires_at")),
            rs.getString("worker_id"),
            rs.getString("last_error"),
            toInstant(rs.getTimestamp("created_at")),
            toInstant(rs.getTimestamp("updated_at"))
    );

    private static final RowMapper<DeliveryAttemptView> ATTEMPT_MAPPER = (rs, rowNum) -> new DeliveryAttemptView(
            rs.getObject("id", UUID.class),
            rs.getInt("attempt_number"),
            rs.getObject("lease_token", UUID.class),
            (Integer) rs.getObject("http_status"),
            rs.getString("response_snippet"),
            rs.getString("error_message"),
            (Integer) rs.getObject("latency_ms"),
            toInstant(rs.getTimestamp("attempted_at"))
    );

    private final JdbcTemplate jdbcTemplate;

    public DeliveryService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public List<DeliverySummary> list(UUID apiKeyId, String statusFilter, UUID endpointIdFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT id, event_id, endpoint_id, status, attempt_count, max_attempts,
                       next_attempt_at, lease_token, lease_expires_at, worker_id,
                       last_error, created_at, updated_at
                FROM deliveries
                WHERE api_key_id = ?
                """);
        List<Object> params = new ArrayList<>();
        params.add(apiKeyId);

        if (statusFilter != null && !statusFilter.isBlank()) {
            String normalized = statusFilter.trim().toUpperCase(java.util.Locale.ROOT);
            if (!VALID_STATUSES.contains(normalized)) {
                throw new BadRequestException("Invalid status filter");
            }
            sql.append(" AND status = ?");
            params.add(normalized);
        }
        if (endpointIdFilter != null) {
            sql.append(" AND endpoint_id = ?");
            params.add(endpointIdFilter);
        }
        sql.append(" ORDER BY created_at DESC LIMIT 200");

        return jdbcTemplate.query(sql.toString(), SUMMARY_MAPPER, params.toArray());
    }

    public DeliveryDetail get(UUID apiKeyId, UUID deliveryId) {
        List<DeliverySummary> rows = jdbcTemplate.query("""
                SELECT id, event_id, endpoint_id, status, attempt_count, max_attempts,
                       next_attempt_at, lease_token, lease_expires_at, worker_id,
                       last_error, created_at, updated_at
                FROM deliveries
                WHERE id = ? AND api_key_id = ?
                """, SUMMARY_MAPPER, deliveryId, apiKeyId);
        if (rows.isEmpty()) {
            throw new NotFoundException("Delivery not found");
        }
        DeliverySummary summary = rows.getFirst();
        List<DeliveryAttemptView> attempts = jdbcTemplate.query("""
                SELECT id, attempt_number, lease_token, http_status,
                       response_snippet, error_message, latency_ms, attempted_at
                FROM delivery_attempts
                WHERE delivery_id = ?
                ORDER BY attempted_at ASC, id ASC
                """, ATTEMPT_MAPPER, deliveryId);
        return new DeliveryDetail(summary, attempts);
    }

    @Transactional
    public DeliverySummary replay(UUID apiKeyId, UUID deliveryId) {
        // Lookup endpoint_id scoped by tenant first, then lock endpoints -> deliveries in global order.
        List<UUID> endpointIds = jdbcTemplate.queryForList("""
                SELECT endpoint_id FROM deliveries
                WHERE id = ? AND api_key_id = ?
                """, UUID.class, deliveryId, apiKeyId);
        if (endpointIds.isEmpty()) {
            throw new NotFoundException("Delivery not found");
        }
        UUID endpointId = endpointIds.getFirst();

        Boolean endpointActive = jdbcTemplate.queryForList("""
                SELECT active FROM endpoints
                WHERE id = ? AND api_key_id = ?
                FOR UPDATE
                """, Boolean.class, endpointId, apiKeyId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Delivery not found"));

        DeliverySummary locked = jdbcTemplate.query("""
                SELECT id, event_id, endpoint_id, status, attempt_count, max_attempts,
                       next_attempt_at, lease_token, lease_expires_at, worker_id,
                       last_error, created_at, updated_at
                FROM deliveries
                WHERE id = ? AND api_key_id = ?
                FOR UPDATE
                """, SUMMARY_MAPPER, deliveryId, apiKeyId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Delivery not found"));

        if (!"DEAD_LETTER".equals(locked.status())) {
            throw new ConflictException("Only DEAD_LETTER deliveries can be replayed");
        }
        if (!Boolean.TRUE.equals(endpointActive)) {
            throw new ConflictException("Cannot replay delivery for a deactivated endpoint");
        }

        jdbcTemplate.update("""
                UPDATE deliveries
                SET status = 'PENDING',
                    attempt_count = 0,
                    next_attempt_at = now(),
                    lease_token = NULL,
                    lease_expires_at = NULL,
                    worker_id = NULL,
                    last_error = NULL,
                    updated_at = now()
                WHERE id = ? AND api_key_id = ?
                """, deliveryId, apiKeyId);

        return jdbcTemplate.queryForObject("""
                SELECT id, event_id, endpoint_id, status, attempt_count, max_attempts,
                       next_attempt_at, lease_token, lease_expires_at, worker_id,
                       last_error, created_at, updated_at
                FROM deliveries
                WHERE id = ? AND api_key_id = ?
                """, SUMMARY_MAPPER, deliveryId, apiKeyId);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    public record DeliverySummary(
            UUID id,
            UUID eventId,
            UUID endpointId,
            String status,
            int attemptCount,
            int maxAttempts,
            Instant nextAttemptAt,
            UUID leaseToken,
            Instant leaseExpiresAt,
            String workerId,
            String lastError,
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record DeliveryAttemptView(
            UUID id,
            int attemptNumber,
            UUID leaseToken,
            Integer httpStatus,
            String responseSnippet,
            String errorMessage,
            Integer latencyMs,
            Instant attemptedAt
    ) {
    }

    public record DeliveryDetail(DeliverySummary delivery, List<DeliveryAttemptView> attempts) {
    }
}
