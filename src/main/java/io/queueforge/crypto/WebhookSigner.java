package io.queueforge.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;

public final class WebhookSigner {

    public static final String HEADER_EVENT_ID = "X-QueueForge-Event-Id";
    public static final String HEADER_TIMESTAMP = "X-QueueForge-Timestamp";
    public static final String HEADER_SIGNATURE = "X-QueueForge-Signature";
    private static final String PREFIX = "v1=";

    private WebhookSigner() {
    }

    public static String sign(String eventId, long unixTimestampSeconds, String rawPayload, String secret) {
        String signedContent = eventId + "." + unixTimestampSeconds + "." + rawPayload;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] digest = mac.doFinal(signedContent.getBytes(StandardCharsets.UTF_8));
            return PREFIX + CryptoUtil.toLowerHex(digest);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }

    public static boolean verify(
            String eventId,
            String timestampHeader,
            String rawPayload,
            String signatureHeader,
            String secret,
            long maxSkewSeconds,
            Instant now
    ) {
        if (isBlank(eventId) || isBlank(timestampHeader) || isBlank(signatureHeader) || isBlank(secret)) {
            return false;
        }
        if (!signatureHeader.startsWith(PREFIX)) {
            return false;
        }
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException e) {
            return false;
        }
        long age = Math.abs(now.getEpochSecond() - timestamp);
        if (age > maxSkewSeconds) {
            return false;
        }
        String expected = sign(eventId, timestamp, rawPayload, secret);
        return CryptoUtil.constantTimeEquals(expected, signatureHeader);
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
