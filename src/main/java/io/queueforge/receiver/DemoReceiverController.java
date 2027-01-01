package io.queueforge.receiver;

import io.queueforge.config.AppProperties;
import io.queueforge.crypto.WebhookSigner;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

@RestController
@RequestMapping("/receiver")
@Conditional(DemoReceiverCondition.class)
public class DemoReceiverController {

    private final long maxSkewSeconds;
    private final AtomicReference<String> signingSecret;
    private final AtomicReference<Mode> mode = new AtomicReference<>(Mode.SUCCEED);
    private final AtomicLong slowDelayMs = new AtomicLong(1500L);
    private final AtomicInteger flakyFailuresRemaining = new AtomicInteger(0);

    private final AtomicInteger totalRequests = new AtomicInteger(0);
    private final AtomicInteger duplicateRequests = new AtomicInteger(0);
    private final AtomicInteger rejectedRequests = new AtomicInteger(0);
    private final Set<String> seenEventIds = ConcurrentHashMap.newKeySet();
    private final List<Receipt> receipts = java.util.Collections.synchronizedList(new ArrayList<>());

    public DemoReceiverController(AppProperties properties) {
        this.maxSkewSeconds = Math.max(1L, properties.getReceiver().getMaxTimestampSkewSeconds());
        this.signingSecret = new AtomicReference<>(properties.getReceiver().getSigningSecret());
    }

    @PostMapping(value = "/webhook", consumes = MediaType.ALL_VALUE)
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = WebhookSigner.HEADER_EVENT_ID, required = false) String eventId,
            @RequestHeader(value = WebhookSigner.HEADER_TIMESTAMP, required = false) String timestamp,
            @RequestHeader(value = WebhookSigner.HEADER_SIGNATURE, required = false) String signature,
            @RequestBody(required = false) String rawBody
    ) {
        String body = rawBody == null ? "" : rawBody;
        totalRequests.incrementAndGet();

        String secret = signingSecret.get();
        if (secret != null && !secret.isBlank()) {
            boolean valid = WebhookSigner.verify(eventId, timestamp, body, signature, secret, maxSkewSeconds, Instant.now());
            if (!valid) {
                rejectedRequests.incrementAndGet();
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("error", "Invalid signature or timestamp"));
            }
        }

        Mode currentMode = mode.get();
        switch (currentMode) {
            case FAIL -> {
                return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                        .body(Map.of("mode", "FAIL"));
            }
            case FLAKY -> {
                int remaining = flakyFailuresRemaining.getAndDecrement();
                if (remaining > 0) {
                    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                            .body(Map.of("mode", "FLAKY", "remaining_failures", remaining - 1));
                }
            }
            case SLOW -> {
                try {
                    Thread.sleep(Math.max(0L, slowDelayMs.get()));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                            .body(Map.of("error", "Interrupted"));
                }
            }
            case SUCCEED -> {
                // proceed normally
            }
        }

        boolean isNew = eventId != null && seenEventIds.add(eventId);
        if (!isNew && eventId != null) {
            duplicateRequests.incrementAndGet();
        } else if (eventId != null) {
            synchronized (receipts) {
                if (receipts.size() >= 500) {
                    receipts.removeFirst();
                }
                receipts.add(new Receipt(eventId, timestamp, body, Instant.now()));
            }
        }

        return ResponseEntity.ok(Map.of(
                "status", "received",
                "duplicate", !isNew,
                "event_id", eventId == null ? "" : eventId
        ));
    }

    @PostMapping("/mode")
    public ResponseEntity<Map<String, Object>> configureMode(@RequestBody ModeRequest request) {
        if (request == null || request.mode() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "mode is required"));
        }
        try {
            return ResponseEntity.ok(configure(request.mode(), request.delayMs(), request.failCount(), request.signingSecret()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", "Invalid mode"));
        }
    }

    public Map<String, Object> configure(String modeName, Long delayMs, Integer failCount, String secret) {
        Mode parsed = Mode.valueOf(modeName.trim().toUpperCase(java.util.Locale.ROOT));
        mode.set(parsed);
        if (delayMs != null) {
            slowDelayMs.set(Math.max(0L, Math.min(30_000L, delayMs)));
        }
        if (failCount != null) {
            flakyFailuresRemaining.set(Math.max(0, failCount));
        }
        if (secret != null) {
            signingSecret.set(secret);
        }
        return status();
    }

    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> reset() {
        return ResponseEntity.ok(resetState());
    }

    public Map<String, Object> resetState() {
        seenEventIds.clear();
        receipts.clear();
        totalRequests.set(0);
        duplicateRequests.set(0);
        rejectedRequests.set(0);
        flakyFailuresRemaining.set(0);
        mode.set(Mode.SUCCEED);
        return status();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("mode", mode.get().name());
        map.put("delay_ms", slowDelayMs.get());
        map.put("flaky_failures_remaining", Math.max(0, flakyFailuresRemaining.get()));
        map.put("total_requests", totalRequests.get());
        map.put("unique_events", seenEventIds.size());
        map.put("duplicate_requests", duplicateRequests.get());
        map.put("rejected_requests", rejectedRequests.get());
        synchronized (receipts) {
            map.put("receipts", List.copyOf(receipts));
        }
        return map;
    }

    public enum Mode {
        SUCCEED, FAIL, SLOW, FLAKY
    }

    public record ModeRequest(String mode, Long delayMs, Integer failCount, String signingSecret) {
    }

    public record Receipt(String eventId, String timestamp, String payload, Instant receivedAt) {
    }
}
