package io.queueforge.api;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.queueforge.api.ApiExceptions.BadRequestException;
import io.queueforge.api.ApiExceptions.PayloadTooLargeException;
import io.queueforge.security.AuthenticatedApiKey;
import io.queueforge.service.EventService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping("/api/v1/events")
@ConditionalOnExpression("('${app.role:all}' == 'all' || '${app.role:all}' == 'api') && '${app.cli:}'.trim().isEmpty()")
public class EventController {

    private final EventService eventService;
    private final ObjectMapper strictMapper;

    public EventController(EventService eventService) {
        this.eventService = eventService;
        this.strictMapper = JsonMapper.builder()
                .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .build();
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> ingest(
            @AuthenticationPrincipal AuthenticatedApiKey principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            HttpServletRequest request
    ) throws IOException {
        long contentLength = request.getContentLengthLong();
        if (contentLength > EventService.MAX_ENVELOPE_BYTES) {
            throw new PayloadTooLargeException("Request exceeds 72 KB envelope limit");
        }

        byte[] bodyBytes = readBounded(request.getInputStream(), EventService.MAX_ENVELOPE_BYTES);
        JsonNode root;
        try {
            root = strictMapper.readTree(new String(bodyBytes, StandardCharsets.UTF_8));
        } catch (JacksonException e) {
            throw new BadRequestException("Invalid JSON body");
        }
        if (root == null || !root.isObject()) {
            throw new BadRequestException("Request body must be a JSON object");
        }

        JsonNode eventTypeNode = root.get("event_type");
        if (eventTypeNode == null || !eventTypeNode.isString()) {
            throw new BadRequestException("event_type must be a string");
        }
        JsonNode payloadNode = root.get("payload");

        var result = eventService.ingestEvent(
                principal.id(),
                idempotencyKey,
                eventTypeNode.asText(),
                payloadNode
        );
        return ResponseEntity.status(result.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(result.responseBody());
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new PayloadTooLargeException("Request exceeds 72 KB envelope limit");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
