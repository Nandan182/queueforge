package io.queueforge.worker;

import io.queueforge.config.AppProperties;
import io.queueforge.crypto.WebhookSigner;
import io.queueforge.ssrf.SsrfBlockedException;
import io.queueforge.ssrf.SsrfValidator;
import okhttp3.ConnectionPool;
import okhttp3.Dns;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
public class WebhookHttpClient {

    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_STORED_SNIPPET_CHARS = 4096;

    private final SsrfValidator ssrfValidator;
    private final OkHttpClient baseClient;
    private final int maxResponseBytes;

    public WebhookHttpClient(SsrfValidator ssrfValidator, AppProperties properties) {
        this.ssrfValidator = ssrfValidator;
        var worker = properties.getWorker();
        this.maxResponseBytes = Math.max(1024, worker.getMaxResponseBytes());
        this.baseClient = new OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(worker.getConnectTimeoutMs(), TimeUnit.MILLISECONDS)
                .readTimeout(worker.getReadTimeoutMs(), TimeUnit.MILLISECONDS)
                .writeTimeout(worker.getReadTimeoutMs(), TimeUnit.MILLISECONDS)
                // Disable cross-send connection pooling so DNS is resolved and verified once per send.
                .connectionPool(new ConnectionPool(0, 1, TimeUnit.SECONDS))
                .build();
    }

    public DeliveryHttpResult sendWebhook(
            String url,
            String eventId,
            long timestampSeconds,
            String rawPayload,
            String signatureHeader
    ) {
        long startNanos = System.nanoTime();
        List<InetAddress> pinnedAddresses;
        try {
            pinnedAddresses = ssrfValidator.resolveAndValidateForUrl(url);
        } catch (SsrfBlockedException e) {
            return DeliveryHttpResult.ssrfBlocked(elapsedMs(startNanos), e.getMessage());
        }

        String expectedHost;
        try {
            expectedHost = stripBrackets(new URI(url).getHost());
        } catch (Exception e) {
            return DeliveryHttpResult.ssrfBlocked(elapsedMs(startNanos), "Malformed URL");
        }

        Dns pinnedDns = hostname -> {
            String normalized = stripBrackets(hostname);
            if (!normalized.equalsIgnoreCase(expectedHost)) {
                throw new SsrfBlockedException("Unexpected DNS lookup host");
            }
            return pinnedAddresses;
        };

        OkHttpClient pinnedClient = baseClient.newBuilder()
                .dns(pinnedDns)
                .build();

        byte[] payloadBytes = rawPayload.getBytes(StandardCharsets.UTF_8);
        Request request = new Request.Builder()
                .url(url)
                .post(RequestBody.create(payloadBytes, JSON_MEDIA_TYPE))
                .header("Content-Type", "application/json")
                .header(WebhookSigner.HEADER_EVENT_ID, eventId)
                .header(WebhookSigner.HEADER_TIMESTAMP, Long.toString(timestampSeconds))
                .header(WebhookSigner.HEADER_SIGNATURE, signatureHeader)
                .build();

        try (Response response = pinnedClient.newCall(request).execute()) {
            int code = response.code();
            String snippet = readBoundedSnippet(response.body(), maxResponseBytes);
            int latencyMs = elapsedMs(startNanos);
            if (code >= 200 && code < 300) {
                return DeliveryHttpResult.success(code, snippet, latencyMs);
            }
            if (code >= 300 && code < 400) {
                return DeliveryHttpResult.failure(code, snippet, "Redirect response rejected (status " + code + ")", latencyMs);
            }
            return DeliveryHttpResult.failure(code, snippet, "HTTP status " + code, latencyMs);
        } catch (SsrfBlockedException e) {
            return DeliveryHttpResult.ssrfBlocked(elapsedMs(startNanos), e.getMessage());
        } catch (UnknownHostException e) {
            if (hasSsrfCause(e)) {
                return DeliveryHttpResult.ssrfBlocked(elapsedMs(startNanos), "Blocked by SSRF policy");
            }
            return DeliveryHttpResult.failure(null, null, "DNS resolution failed", elapsedMs(startNanos));
        } catch (IOException e) {
            if (hasSsrfCause(e)) {
                return DeliveryHttpResult.ssrfBlocked(elapsedMs(startNanos), "Blocked by SSRF policy");
            }
            String message = e.getClass().getSimpleName();
            if (e.getMessage() != null && !e.getMessage().isBlank()) {
                message = message + ": " + truncate(e.getMessage(), 256);
            }
            return DeliveryHttpResult.failure(null, null, message, elapsedMs(startNanos));
        }
    }

    private static String readBoundedSnippet(ResponseBody body, int maxBytes) throws IOException {
        if (body == null) {
            return "";
        }
        try (InputStream in = body.byteStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int total = 0;
            int read;
            while (total < maxBytes && (read = in.read(buffer, 0, Math.min(buffer.length, maxBytes - total))) != -1) {
                out.write(buffer, 0, read);
                total += read;
            }
            return truncate(out.toString(StandardCharsets.UTF_8), MAX_STORED_SNIPPET_CHARS);
        }
    }

    private static boolean hasSsrfCause(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 10) {
            if (cur instanceof SsrfBlockedException) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private static int elapsedMs(long startNanos) {
        return (int) Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    private static String stripBrackets(String host) {
        if (host == null) return "";
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    public enum Outcome {
        SUCCESS,
        FAILURE,
        SSRF_BLOCKED
    }

    public record DeliveryHttpResult(
            Outcome outcome,
            Integer httpStatus,
            String responseSnippet,
            String errorMessage,
            int latencyMs
    ) {
        public static DeliveryHttpResult success(int status, String snippet, int latencyMs) {
            return new DeliveryHttpResult(Outcome.SUCCESS, status, snippet, null, latencyMs);
        }

        public static DeliveryHttpResult failure(Integer status, String snippet, String error, int latencyMs) {
            return new DeliveryHttpResult(Outcome.FAILURE, status, snippet, error, latencyMs);
        }

        public static DeliveryHttpResult ssrfBlocked(int latencyMs, String reason) {
            return new DeliveryHttpResult(Outcome.SSRF_BLOCKED, null, null,
                    "Blocked by SSRF policy" + (reason != null && !reason.isBlank() ? ": " + truncate(reason, 200) : ""),
                    latencyMs);
        }
    }
}
