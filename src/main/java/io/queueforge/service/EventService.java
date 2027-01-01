package io.queueforge.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.queueforge.api.ApiExceptions.BadRequestException;
import io.queueforge.api.ApiExceptions.ConflictException;
import io.queueforge.api.ApiExceptions.PayloadTooLargeException;
import io.queueforge.config.AppProperties;
import io.queueforge.crypto.CryptoUtil;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class EventService {

    public static final int MAX_PAYLOAD_BYTES = 65_536;
    public static final int MAX_ENVELOPE_BYTES = 73_728;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;
    private static final Pattern EVENT_TYPE_PATTERN = Pattern.compile("^[a-zA-Z0-9._:-]{1,128}$");

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final int defaultMaxAttempts;

    public EventService(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper, AppProperties properties) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper;
        this.defaultMaxAttempts = Math.max(1, properties.getWorker().getMaxAttempts());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IngestResult ingestEvent(UUID apiKeyId, String idempotencyKeyHeader, String eventType, JsonNode payloadNode) {
        String idempotencyKey = validateIdempotencyKey(idempotencyKeyHeader);
        String validatedEventType = validateEventType(eventType);
        if (payloadNode == null || !payloadNode.isObject()) {
            throw new BadRequestException("payload must be a JSON object");
        }

        String rawPayload;
        String canonicalPayload;
        try {
            rawPayload = objectMapper.writeValueAsString(payloadNode);
            canonicalPayload = objectMapper.writeValueAsString(canonicalize(payloadNode));
        } catch (JsonProcessingException e) {
            throw new BadRequestException("Invalid JSON payload");
        }

        if (rawPayload.getBytes(StandardCharsets.UTF_8).length > MAX_PAYLOAD_BYTES) {
            throw new PayloadTooLargeException("Event payload exceeds 64 KB limit");
        }

        String requestHash = CryptoUtil.sha256Hex(validatedEventType + "\n" + canonicalPayload);

        // Step 1: Single-transaction idempotency claim via unique-index lock.
        int inserted = jdbcTemplate.update("""
                INSERT INTO idempotency_keys (api_key_id, idempotency_key, request_hash, response_status, response_body)
                VALUES (?, ?, ?, 0, '{}')
                ON CONFLICT (api_key_id, idempotency_key) DO NOTHING
                """, apiKeyId, idempotencyKey, requestHash);

        // Step 2: Conflict -> verify request hash and replay stored response verbatim.
        if (inserted == 0) {
            StoredIdempotency existing = jdbcTemplate.queryForObject("""
                    SELECT request_hash, response_status, response_body
                    FROM idempotency_keys
                    WHERE api_key_id = ? AND idempotency_key = ?
                    """, (rs, rowNum) -> new StoredIdempotency(
                    rs.getString("request_hash"),
                    rs.getInt("response_status"),
                    rs.getString("response_body")
            ), apiKeyId, idempotencyKey);

            if (existing == null || !CryptoUtil.constantTimeEquals(requestHash, existing.requestHash())) {
                throw new ConflictException("Idempotency-Key already used with a different request");
            }
            return new IngestResult(existing.responseStatus(), existing.responseBody());
        }

        // Step 3: Insert event, fan out to active matching endpoints, finalize idempotency record.
        UUID eventId = UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO events (id, api_key_id, event_type, payload, raw_payload, created_at)
                VALUES (?, ?, ?, CAST(? AS jsonb), ?, now())
                """, eventId, apiKeyId, validatedEventType, rawPayload, rawPayload);

        int deliveriesCreated = jdbcTemplate.update("""
                INSERT INTO deliveries (
                    id, api_key_id, event_id, endpoint_id,
                    status, attempt_count, max_attempts, next_attempt_at,
                    created_at, updated_at
                )
                SELECT gen_random_uuid(), ?, ?, e.id,
                       'PENDING', 0, ?, now(),
                       now(), now()
                FROM endpoints e
                WHERE e.api_key_id = ?
                  AND e.active = true
                  AND (cardinality(e.event_types) = 0
                       OR '*' = ANY(e.event_types)
                       OR ? = ANY(e.event_types))
                """, apiKeyId, eventId, defaultMaxAttempts, apiKeyId, validatedEventType);

        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("event_id", eventId.toString());
        bodyMap.put("event_type", validatedEventType);
        bodyMap.put("deliveries_created", deliveriesCreated);
        String responseBody;
        try {
            responseBody = objectMapper.writeValueAsString(bodyMap);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize response", e);
        }

        jdbcTemplate.update("""
                UPDATE idempotency_keys
                SET response_status = 201, response_body = ?
                WHERE api_key_id = ? AND idempotency_key = ?
                """, responseBody, apiKeyId, idempotencyKey);

        return new IngestResult(201, responseBody);
    }

    private String validateIdempotencyKey(String header) {
        if (header == null || header.isBlank()) {
            throw new BadRequestException("Idempotency-Key header is required");
        }
        String trimmed = header.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new BadRequestException("Idempotency-Key exceeds maximum length of " + MAX_IDEMPOTENCY_KEY_LENGTH);
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new BadRequestException("Idempotency-Key contains invalid control characters");
            }
        }
        return trimmed;
    }

    private String validateEventType(String eventType) {
        if (eventType == null || eventType.isBlank()) {
            throw new BadRequestException("event_type is required");
        }
        String trimmed = eventType.trim();
        if (!EVENT_TYPE_PATTERN.matcher(trimmed).matches()) {
            throw new BadRequestException("Invalid event_type format");
        }
        return trimmed;
    }

    private Object canonicalize(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (var entry : node.properties()) {
                sorted.put(entry.getKey(), canonicalize(entry.getValue()));
            }
            return sorted;
        }
        if (node.isArray()) {
            List<Object> items = new ArrayList<>(node.size());
            for (JsonNode item : node) {
                items.add(canonicalize(item));
            }
            return items;
        }
        if (node.isNumber()) {
            return node.numberValue();
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isTextual()) {
            return node.textValue();
        }
        return null;
    }

    public record IngestResult(int status, String responseBody) {
    }

    private record StoredIdempotency(String requestHash, int responseStatus, String responseBody) {
    }
}
