package io.queueforge.service;

import io.queueforge.api.ApiExceptions.BadRequestException;
import io.queueforge.api.ApiExceptions.ConflictException;
import io.queueforge.api.ApiExceptions.NotFoundException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Cross-tenant administrative queries and operations for the authenticated Admin Console.
 * Every mutation reuses the existing tenant-scoped service methods after resolving the owning api_key_id.
 */
@Service
public class AdminService {

    private static final Set<String> VALID_STATUSES = Set.of("PENDING", "IN_FLIGHT", "DELIVERED", "DEAD_LETTER");

    private static final RowMapper<AdminApiKeyView> API_KEY_MAPPER = (rs, rowNum) -> new AdminApiKeyView(
            rs.getObject("id", UUID.class),
            rs.getString("name"),
            rs.getString("key_prefix"),
            rs.getBoolean("active"),
            toInstant(rs.getTimestamp("created_at"))
    );

    private static final RowMapper<AdminEndpointView> ENDPOINT_MAPPER = (rs, rowNum) -> {
        Array arr = rs.getArray("event_types");
        List<String> eventTypes = arr == null ? List.of() : Arrays.asList((String[]) arr.getArray());
        return new AdminEndpointView(
                rs.getObject("id", UUID.class),
                rs.getObject("api_key_id", UUID.class),
                rs.getString("api_key_name"),
                rs.getString("api_key_prefix"),
                rs.getString("url"),
                rs.getString("description"),
                eventTypes,
                rs.getBoolean("active"),
                toInstant(rs.getTimestamp("deactivated_at")),
                rs.getString("circuit_state"),
                rs.getInt("consecutive_failures"),
                rs.getInt("circuit_open_count"),
                toInstant(rs.getTimestamp("circuit_open_until")),
                rs.getLong("circuit_deferrals"),
                toInstant(rs.getTimestamp("created_at"))
        );
    };

    private static final RowMapper<AdminDeliveryRow> DELIVERY_MAPPER = (rs, rowNum) -> new AdminDeliveryRow(
            rs.getObject("id", UUID.class),
            rs.getObject("api_key_id", UUID.class),
            rs.getString("api_key_name"),
            rs.getString("api_key_prefix"),
            rs.getObject("event_id", UUID.class),
            rs.getString("event_type"),
            rs.getObject("endpoint_id", UUID.class),
            rs.getString("endpoint_url"),
            rs.getBoolean("endpoint_active"),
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

    private final JdbcTemplate jdbcTemplate;
    private final EndpointService endpointService;
    private final DeliveryService deliveryService;

    public AdminService(
            JdbcTemplate jdbcTemplate,
            EndpointService endpointService,
            DeliveryService deliveryService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.endpointService = endpointService;
        this.deliveryService = deliveryService;
    }

    public DashboardSummary getDashboardSummary() {
        var counts = jdbcTemplate.queryForMap("""
                SELECT
                    COUNT(*) FILTER (WHERE status = 'PENDING') AS pending_count,
                    COUNT(*) FILTER (WHERE status = 'IN_FLIGHT') AS in_flight_count,
                    COUNT(*) FILTER (WHERE status = 'DELIVERED') AS delivered_count,
                    COUNT(*) FILTER (WHERE status = 'DEAD_LETTER') AS dead_letter_count
                FROM deliveries
                """);
        var epCounts = jdbcTemplate.queryForMap("""
                SELECT
                    COUNT(*) AS total_endpoints,
                    COUNT(*) FILTER (WHERE active = true) AS active_endpoints,
                    COUNT(*) FILTER (WHERE active = true AND circuit_state = 'CLOSED') AS closed_count,
                    COUNT(*) FILTER (WHERE active = true AND circuit_state = 'OPEN') AS open_count,
                    COUNT(*) FILTER (WHERE active = true AND circuit_state = 'HALF_OPEN') AS half_open_count,
                    COALESCE(SUM(circuit_deferrals), 0) AS total_deferrals
                FROM endpoints
                """);
        Integer apiKeyCount = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM api_keys WHERE active = true", Integer.class);

        List<ActiveLeaseRow> activeLeases = jdbcTemplate.query("""
                SELECT d.id, d.worker_id, d.lease_token, d.lease_expires_at, d.attempt_count,
                       d.max_attempts, e.url AS endpoint_url, ak.name AS api_key_name, ev.event_type
                FROM deliveries d
                JOIN endpoints e ON e.id = d.endpoint_id
                JOIN api_keys ak ON ak.id = d.api_key_id
                JOIN events ev ON ev.id = d.event_id
                WHERE d.status = 'IN_FLIGHT'
                ORDER BY d.lease_expires_at ASC NULLS LAST
                LIMIT 25
                """, (rs, rowNum) -> new ActiveLeaseRow(
                rs.getObject("id", UUID.class),
                rs.getString("worker_id"),
                rs.getObject("lease_token", UUID.class),
                toInstant(rs.getTimestamp("lease_expires_at")),
                rs.getInt("attempt_count"),
                rs.getInt("max_attempts"),
                rs.getString("endpoint_url"),
                rs.getString("api_key_name"),
                rs.getString("event_type")
        ));

        List<RecentActivityRow> recentActivity = jdbcTemplate.query("""
                SELECT da.id, da.delivery_id, da.attempt_number, da.http_status, da.error_message,
                       da.latency_ms, da.attempted_at, d.status AS delivery_status,
                       ak.name AS api_key_name, ev.event_type
                FROM delivery_attempts da
                JOIN deliveries d ON d.id = da.delivery_id
                JOIN api_keys ak ON ak.id = d.api_key_id
                JOIN events ev ON ev.id = d.event_id
                ORDER BY da.attempted_at DESC, da.id DESC
                LIMIT 12
                """, (rs, rowNum) -> new RecentActivityRow(
                rs.getObject("id", UUID.class),
                rs.getObject("delivery_id", UUID.class),
                rs.getInt("attempt_number"),
                (Integer) rs.getObject("http_status"),
                rs.getString("error_message"),
                (Integer) rs.getObject("latency_ms"),
                toInstant(rs.getTimestamp("attempted_at")),
                rs.getString("delivery_status"),
                rs.getString("api_key_name"),
                rs.getString("event_type")
        ));

        long pending = asLong(counts.get("pending_count"));
        long inFlight = asLong(counts.get("in_flight_count"));
        long delivered = asLong(counts.get("delivered_count"));
        long deadLetter = asLong(counts.get("dead_letter_count"));
        long total = pending + inFlight + delivered + deadLetter;

        return new DashboardSummary(
                pending,
                inFlight,
                delivered,
                deadLetter,
                total,
                apiKeyCount == null ? 0L : apiKeyCount,
                asLong(epCounts.get("total_endpoints")),
                asLong(epCounts.get("active_endpoints")),
                asLong(epCounts.get("closed_count")),
                asLong(epCounts.get("open_count")),
                asLong(epCounts.get("half_open_count")),
                asLong(epCounts.get("total_deferrals")),
                activeLeases,
                recentActivity,
                listEndpoints(),
                Instant.now()
        );
    }

    public List<AdminApiKeyView> listApiKeys() {
        return jdbcTemplate.query("""
                SELECT id, name, key_prefix, active, created_at
                FROM api_keys
                ORDER BY created_at DESC
                """, API_KEY_MAPPER);
    }

    public List<AdminEndpointView> listEndpoints() {
        return jdbcTemplate.query("""
                SELECT e.id, e.api_key_id, ak.name AS api_key_name, ak.key_prefix AS api_key_prefix,
                       e.url, e.description, e.event_types, e.active, e.deactivated_at,
                       e.circuit_state, e.consecutive_failures, e.circuit_open_count,
                       e.circuit_open_until, e.circuit_deferrals, e.created_at
                FROM endpoints e
                JOIN api_keys ak ON ak.id = e.api_key_id
                ORDER BY e.active DESC, e.created_at DESC
                """, ENDPOINT_MAPPER);
    }

    public List<AdminDeliveryRow> listDeliveries(String statusFilter, UUID apiKeyFilter, UUID endpointFilter) {
        StringBuilder sql = new StringBuilder("""
                SELECT d.id, d.api_key_id, ak.name AS api_key_name, ak.key_prefix AS api_key_prefix,
                       d.event_id, ev.event_type, d.endpoint_id, e.url AS endpoint_url, e.active AS endpoint_active,
                       d.status, d.attempt_count, d.max_attempts, d.next_attempt_at,
                       d.lease_token, d.lease_expires_at, d.worker_id, d.last_error,
                       d.created_at, d.updated_at
                FROM deliveries d
                JOIN api_keys ak ON ak.id = d.api_key_id
                JOIN events ev ON ev.id = d.event_id
                JOIN endpoints e ON e.id = d.endpoint_id
                WHERE 1=1
                """);
        List<Object> params = new ArrayList<>();
        if (statusFilter != null && !statusFilter.isBlank()) {
            String norm = statusFilter.trim().toUpperCase(java.util.Locale.ROOT);
            if (!VALID_STATUSES.contains(norm)) {
                throw new BadRequestException("Invalid status filter");
            }
            sql.append(" AND d.status = ?");
            params.add(norm);
        }
        if (apiKeyFilter != null) {
            sql.append(" AND d.api_key_id = ?");
            params.add(apiKeyFilter);
        }
        if (endpointFilter != null) {
            sql.append(" AND d.endpoint_id = ?");
            params.add(endpointFilter);
        }
        sql.append(" ORDER BY d.created_at DESC LIMIT 200");
        return jdbcTemplate.query(sql.toString(), DELIVERY_MAPPER, params.toArray());
    }

    public List<AdminDeliveryRow> listDlq() {
        return listDeliveries("DEAD_LETTER", null, null);
    }

    public AdminDeliveryDetail getDeliveryDetail(UUID deliveryId) {
        List<AdminDeliveryRow> rows = jdbcTemplate.query("""
                SELECT d.id, d.api_key_id, ak.name AS api_key_name, ak.key_prefix AS api_key_prefix,
                       d.event_id, ev.event_type, d.endpoint_id, e.url AS endpoint_url, e.active AS endpoint_active,
                       d.status, d.attempt_count, d.max_attempts, d.next_attempt_at,
                       d.lease_token, d.lease_expires_at, d.worker_id, d.last_error,
                       d.created_at, d.updated_at
                FROM deliveries d
                JOIN api_keys ak ON ak.id = d.api_key_id
                JOIN events ev ON ev.id = d.event_id
                JOIN endpoints e ON e.id = d.endpoint_id
                WHERE d.id = ?
                """, DELIVERY_MAPPER, deliveryId);
        if (rows.isEmpty()) {
            throw new NotFoundException("Delivery not found");
        }
        AdminDeliveryRow row = rows.getFirst();
        String rawPayload = jdbcTemplate.queryForObject(
                "SELECT raw_payload FROM events WHERE id = ?",
                String.class,
                row.eventId()
        );
        var detail = deliveryService.get(row.apiKeyId(), deliveryId);
        return new AdminDeliveryDetail(row, rawPayload == null ? "{}" : rawPayload, detail.attempts());
    }

    public EndpointService.CreatedEndpointResponse createEndpoint(
            UUID apiKeyId,
            String url,
            String description,
            String eventTypesCsv
    ) {
        Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM api_keys WHERE id = ? AND active = true",
                Integer.class,
                apiKeyId
        );
        if (exists == null || exists == 0) {
            throw new BadRequestException("Select an active API key");
        }
        List<String> eventTypes = parseCsvEventTypes(eventTypesCsv);
        return endpointService.create(apiKeyId, new EndpointService.CreateEndpointRequest(url, description, eventTypes));
    }

    public EndpointService.DeactivateEndpointResponse deactivateEndpoint(UUID endpointId) {
        UUID ownerKeyId = findEndpointOwner(endpointId);
        return endpointService.deactivate(ownerKeyId, endpointId);
    }

    public EndpointService.RotateSecretResponse rotateEndpointSecret(UUID endpointId) {
        UUID ownerKeyId = findEndpointOwner(endpointId);
        return endpointService.rotateSecret(ownerKeyId, endpointId);
    }

    public DeliveryService.DeliverySummary replaySingle(UUID deliveryId) {
        UUID ownerKeyId = findDeliveryOwner(deliveryId);
        return deliveryService.replay(ownerKeyId, deliveryId);
    }

    public BulkReplayResult replayBulk(List<UUID> selectedIds, boolean replayAllEligible) {
        List<UUID> targetIds;
        if (replayAllEligible) {
            targetIds = jdbcTemplate.queryForList("""
                    SELECT d.id
                    FROM deliveries d
                    JOIN endpoints e ON e.id = d.endpoint_id
                    WHERE d.status = 'DEAD_LETTER' AND e.active = true
                    ORDER BY d.created_at ASC
                    LIMIT 500
                    """, UUID.class);
        } else {
            targetIds = selectedIds == null ? List.of() : selectedIds.stream().distinct().limit(500).toList();
        }

        int replayed = 0;
        int skipped = 0;
        for (UUID id : targetIds) {
            try {
                UUID owner = findDeliveryOwner(id);
                deliveryService.replay(owner, id);
                replayed++;
            } catch (ConflictException | NotFoundException e) {
                skipped++;
            }
        }
        return new BulkReplayResult(replayed, skipped);
    }

    private UUID findEndpointOwner(UUID endpointId) {
        List<UUID> rows = jdbcTemplate.queryForList(
                "SELECT api_key_id FROM endpoints WHERE id = ?",
                UUID.class,
                endpointId
        );
        if (rows.isEmpty()) {
            throw new NotFoundException("Endpoint not found");
        }
        return rows.getFirst();
    }

    private UUID findDeliveryOwner(UUID deliveryId) {
        List<UUID> rows = jdbcTemplate.queryForList(
                "SELECT api_key_id FROM deliveries WHERE id = ?",
                UUID.class,
                deliveryId
        );
        if (rows.isEmpty()) {
            throw new NotFoundException("Delivery not found");
        }
        return rows.getFirst();
    }

    private static List<String> parseCsvEventTypes(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }

    private static long asLong(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    public record AdminApiKeyView(UUID id, String name, String keyPrefix, boolean active, Instant createdAt) {
    }

    public record AdminEndpointView(
            UUID id,
            UUID apiKeyId,
            String apiKeyName,
            String apiKeyPrefix,
            String url,
            String description,
            List<String> eventTypes,
            boolean active,
            Instant deactivatedAt,
            String circuitState,
            int consecutiveFailures,
            int circuitOpenCount,
            Instant circuitOpenUntil,
            long circuitDeferrals,
            Instant createdAt
    ) {
    }

    public record AdminDeliveryRow(
            UUID id,
            UUID apiKeyId,
            String apiKeyName,
            String apiKeyPrefix,
            UUID eventId,
            String eventType,
            UUID endpointId,
            String endpointUrl,
            boolean endpointActive,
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

    public record AdminDeliveryDetail(
            AdminDeliveryRow delivery,
            String rawPayload,
            List<DeliveryService.DeliveryAttemptView> attempts
    ) {
    }

    public record ActiveLeaseRow(
            UUID deliveryId,
            String workerId,
            UUID leaseToken,
            Instant leaseExpiresAt,
            int attemptCount,
            int maxAttempts,
            String endpointUrl,
            String apiKeyName,
            String eventType
    ) {
    }

    public record RecentActivityRow(
            UUID attemptId,
            UUID deliveryId,
            int attemptNumber,
            Integer httpStatus,
            String errorMessage,
            Integer latencyMs,
            Instant attemptedAt,
            String deliveryStatus,
            String apiKeyName,
            String eventType
    ) {
    }

    public record DashboardSummary(
            long pendingCount,
            long inFlightCount,
            long deliveredCount,
            long deadLetterCount,
            long totalDeliveries,
            long activeApiKeys,
            long totalEndpoints,
            long activeEndpoints,
            long closedCircuits,
            long openCircuits,
            long halfOpenCircuits,
            long totalDeferrals,
            List<ActiveLeaseRow> activeLeases,
            List<RecentActivityRow> recentActivity,
            List<AdminEndpointView> endpoints,
            Instant generatedAt
    ) {
        public double deliveredWidth() { return barWidth(deliveredCount); }
        public double inFlightWidth() { return barWidth(inFlightCount); }
        public double pendingWidth() { return barWidth(pendingCount); }
        public double deadLetterWidth() { return barWidth(deadLetterCount); }
        public double inFlightX() { return deliveredWidth(); }
        public double pendingX() { return deliveredWidth() + inFlightWidth(); }
        public double deadLetterX() { return deliveredWidth() + inFlightWidth() + pendingWidth(); }
        public int deliveredPct() { return pct(deliveredCount); }
        public int inFlightPct() { return pct(inFlightCount); }
        public int pendingPct() { return pct(pendingCount); }
        public int deadLetterPct() { return pct(deadLetterCount); }

        private double barWidth(long count) {
            return totalDeliveries == 0 ? 0.0 : (count * 600.0) / totalDeliveries;
        }

        private int pct(long count) {
            return totalDeliveries == 0 ? 0 : (int) Math.round((count * 100.0) / totalDeliveries);
        }
    }

    public record BulkReplayResult(int replayedCount, int skippedCount) {
    }
}
