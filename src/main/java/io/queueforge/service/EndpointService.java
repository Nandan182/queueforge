package io.queueforge.service;

import io.queueforge.api.ApiExceptions.BadRequestException;
import io.queueforge.api.ApiExceptions.NotFoundException;
import io.queueforge.crypto.CryptoUtil;
import io.queueforge.crypto.SecretEncryptionService;
import io.queueforge.ssrf.SsrfBlockedException;
import io.queueforge.ssrf.SsrfValidator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class EndpointService {

    private static final int MAX_DESCRIPTION_LENGTH = 500;
    private static final int MAX_EVENT_TYPES = 50;
    private static final Pattern EVENT_TYPE_SUBSCRIPTION_PATTERN = Pattern.compile("^(\\*|[a-zA-Z0-9._:-]{1,128})$");
    private static final String SECRET_PREFIX = "whsec_";

    private static final RowMapper<EndpointView> VIEW_MAPPER = (rs, rowNum) -> {
        Array arr = rs.getArray("event_types");
        List<String> eventTypes = arr == null ? List.of() : Arrays.asList((String[]) arr.getArray());
        return new EndpointView(
                rs.getObject("id", UUID.class),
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
                toInstant(rs.getTimestamp("created_at")),
                toInstant(rs.getTimestamp("updated_at"))
        );
    };

    private final JdbcTemplate jdbcTemplate;
    private final SsrfValidator ssrfValidator;
    private final SecretEncryptionService encryptionService;

    public EndpointService(
            JdbcTemplate jdbcTemplate,
            SsrfValidator ssrfValidator,
            SecretEncryptionService encryptionService
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.ssrfValidator = ssrfValidator;
        this.encryptionService = encryptionService;
    }

    @Transactional
    public CreatedEndpointResponse create(UUID apiKeyId, CreateEndpointRequest request) {
        if (request == null || request.url() == null || request.url().isBlank()) {
            throw new BadRequestException("url is required");
        }
        String url = request.url().trim();
        validateUrlOrThrow(url);

        String description = sanitizeDescription(request.description());
        List<String> eventTypes = validateEventTypes(request.eventTypes());

        UUID endpointId = UUID.randomUUID();
        String rawSecret = SECRET_PREFIX + CryptoUtil.randomBase64Url(32);
        var encrypted = encryptionService.encrypt(endpointId, rawSecret);

        jdbcTemplate.update((Connection conn) -> {
            PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO endpoints (
                        id, api_key_id, url, description, event_types,
                        encrypted_secret, secret_iv, active, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, true, now(), now())
                    """);
            ps.setObject(1, endpointId);
            ps.setObject(2, apiKeyId);
            ps.setString(3, url);
            ps.setString(4, description);
            ps.setArray(5, conn.createArrayOf("text", eventTypes.toArray(String[]::new)));
            ps.setBytes(6, encrypted.ciphertext());
            ps.setBytes(7, encrypted.iv());
            return ps;
        });

        EndpointView view = get(apiKeyId, endpointId);
        return new CreatedEndpointResponse(view, rawSecret);
    }

    public List<EndpointView> list(UUID apiKeyId) {
        return jdbcTemplate.query("""
                SELECT id, url, description, event_types, active, deactivated_at,
                       circuit_state, consecutive_failures, circuit_open_count,
                       circuit_open_until, circuit_deferrals, created_at, updated_at
                FROM endpoints
                WHERE api_key_id = ?
                ORDER BY created_at DESC
                """, VIEW_MAPPER, apiKeyId);
    }

    public EndpointView get(UUID apiKeyId, UUID endpointId) {
        List<EndpointView> rows = jdbcTemplate.query("""
                SELECT id, url, description, event_types, active, deactivated_at,
                       circuit_state, consecutive_failures, circuit_open_count,
                       circuit_open_until, circuit_deferrals, created_at, updated_at
                FROM endpoints
                WHERE id = ? AND api_key_id = ?
                """, VIEW_MAPPER, endpointId, apiKeyId);
        if (rows.isEmpty()) {
            throw new NotFoundException("Endpoint not found");
        }
        return rows.getFirst();
    }

    @Transactional
    public EndpointView update(UUID apiKeyId, UUID endpointId, UpdateEndpointRequest request) {
        if (request == null) {
            throw new BadRequestException("Request body is required");
        }
        EndpointView existing = jdbcTemplate.query("""
                SELECT id, url, description, event_types, active, deactivated_at,
                       circuit_state, consecutive_failures, circuit_open_count,
                       circuit_open_until, circuit_deferrals, created_at, updated_at
                FROM endpoints
                WHERE id = ? AND api_key_id = ?
                FOR UPDATE
                """, VIEW_MAPPER, endpointId, apiKeyId).stream().findFirst()
                .orElseThrow(() -> new NotFoundException("Endpoint not found"));

        String newUrl = existing.url();
        if (request.url() != null) {
            newUrl = request.url().trim();
            validateUrlOrThrow(newUrl);
        }
        String newDescription = request.description() != null
                ? sanitizeDescription(request.description())
                : existing.description();
        List<String> newEventTypes = request.eventTypes() != null
                ? validateEventTypes(request.eventTypes())
                : existing.eventTypes();

        final String finalUrl = newUrl;
        final String finalDescription = newDescription;
        jdbcTemplate.update((Connection conn) -> {
            PreparedStatement ps = conn.prepareStatement("""
                    UPDATE endpoints
                    SET url = ?, description = ?, event_types = ?, updated_at = now()
                    WHERE id = ? AND api_key_id = ?
                    """);
            ps.setString(1, finalUrl);
            ps.setString(2, finalDescription);
            ps.setArray(3, conn.createArrayOf("text", newEventTypes.toArray(String[]::new)));
            ps.setObject(4, endpointId);
            ps.setObject(5, apiKeyId);
            return ps;
        });

        return get(apiKeyId, endpointId);
    }

    @Transactional
    public RotateSecretResponse rotateSecret(UUID apiKeyId, UUID endpointId) {
        List<UUID> found = jdbcTemplate.queryForList("""
                SELECT id FROM endpoints
                WHERE id = ? AND api_key_id = ?
                FOR UPDATE
                """, UUID.class, endpointId, apiKeyId);
        if (found.isEmpty()) {
            throw new NotFoundException("Endpoint not found");
        }
        String newSecret = SECRET_PREFIX + CryptoUtil.randomBase64Url(32);
        var encrypted = encryptionService.encrypt(endpointId, newSecret);
        jdbcTemplate.update("""
                UPDATE endpoints
                SET encrypted_secret = ?, secret_iv = ?, updated_at = now()
                WHERE id = ? AND api_key_id = ?
                """, encrypted.ciphertext(), encrypted.iv(), endpointId, apiKeyId);
        return new RotateSecretResponse(endpointId, newSecret);
    }

    @Transactional
    public DeactivateEndpointResponse deactivate(UUID apiKeyId, UUID endpointId) {
        // Lock endpoint first to maintain consistent global lock order with workers.
        List<UUID> found = jdbcTemplate.queryForList("""
                SELECT id FROM endpoints
                WHERE id = ? AND api_key_id = ?
                FOR UPDATE
                """, UUID.class, endpointId, apiKeyId);
        if (found.isEmpty()) {
            throw new NotFoundException("Endpoint not found");
        }

        jdbcTemplate.update("""
                UPDATE endpoints
                SET active = false,
                    deactivated_at = COALESCE(deactivated_at, now()),
                    updated_at = now()
                WHERE id = ? AND api_key_id = ?
                """, endpointId, apiKeyId);

        int deadLettered = jdbcTemplate.update("""
                UPDATE deliveries
                SET status = 'DEAD_LETTER',
                    last_error = 'Endpoint deactivated',
                    lease_token = NULL,
                    lease_expires_at = NULL,
                    worker_id = NULL,
                    updated_at = now()
                WHERE endpoint_id = ?
                  AND api_key_id = ?
                  AND status = 'PENDING'
                """, endpointId, apiKeyId);

        return new DeactivateEndpointResponse(endpointId, false, deadLettered);
    }

    private void validateUrlOrThrow(String url) {
        try {
            ssrfValidator.validateRegistrationUrl(url);
        } catch (SsrfBlockedException e) {
            throw new BadRequestException("Endpoint URL rejected: " + e.getMessage());
        }
    }

    private String sanitizeDescription(String description) {
        if (description == null) {
            return null;
        }
        String trimmed = description.trim();
        if (trimmed.length() > MAX_DESCRIPTION_LENGTH) {
            throw new BadRequestException("description exceeds maximum length of " + MAX_DESCRIPTION_LENGTH);
        }
        return trimmed.isEmpty() ? null : trimmed;
    }

    private List<String> validateEventTypes(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > MAX_EVENT_TYPES) {
            throw new BadRequestException("event_types exceeds maximum count of " + MAX_EVENT_TYPES);
        }
        return raw.stream().map(item -> {
            if (item == null || item.isBlank()) {
                throw new BadRequestException("event_types entries must be non-blank");
            }
            String trimmed = item.trim();
            if (!EVENT_TYPE_SUBSCRIPTION_PATTERN.matcher(trimmed).matches()) {
                throw new BadRequestException("Invalid event_types entry");
            }
            return trimmed;
        }).distinct().toList();
    }

    private static Instant toInstant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    public record CreateEndpointRequest(String url, String description, List<String> eventTypes) {
    }

    public record UpdateEndpointRequest(String url, String description, List<String> eventTypes) {
    }

    public record EndpointView(
            UUID id,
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
            Instant createdAt,
            Instant updatedAt
    ) {
    }

    public record CreatedEndpointResponse(EndpointView endpoint, String secret) {
    }

    public record RotateSecretResponse(UUID endpointId, String secret) {
    }

    public record DeactivateEndpointResponse(UUID id, boolean active, int deadLetteredDeliveries) {
    }
}
