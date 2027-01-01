package io.queueforge;

import com.sun.net.httpserver.HttpServer;
import io.queueforge.config.AppProperties;
import io.queueforge.crypto.WebhookSigner;
import io.queueforge.ssrf.SsrfBlockedException;
import io.queueforge.ssrf.SsrfValidator;
import io.queueforge.worker.WebhookHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SsrfAndHmacSecurityTest {

    private final SsrfValidator prodValidator = new SsrfValidator(false, host -> {
        if ("public.example".equalsIgnoreCase(host)) {
            return List.of(InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, 34}));
        }
        if ("mixed.example".equalsIgnoreCase(host)) {
            return List.of(
                    InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, 34}),
                    InetAddress.getByAddress(host, new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})
            );
        }
        if ("ipv4mapped.example".equalsIgnoreCase(host)) {
            return List.of(InetAddress.getByAddress(host, new byte[]{
                    0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 127, 0, 0, 1
            }));
        }
        return List.of(InetAddress.getByAddress(host, new byte[]{127, 0, 0, 1}));
    });

    @ParameterizedTest
    @ValueSource(strings = {
            "http://public.example/webhook",
            "https://0.0.0.0/webhook",
            "https://127.0.0.1/webhook",
            "https://10.0.0.1/webhook",
            "https://100.64.0.1/webhook",
            "https://169.254.169.254/latest/meta-data/",
            "https://172.16.0.1/webhook",
            "https://192.168.1.1/webhook",
            "https://224.0.0.1/webhook",
            "https://240.0.0.1/webhook",
            "https://[::]/webhook",
            "https://[::1]/webhook",
            "https://[::ffff:127.0.0.1]/webhook",
            "https://[::ffff:93.184.216.34]/webhook",
            "https://[64:ff9b::169.254.169.254]/webhook",
            "https://[64:ff9b:1::1]/webhook",
            "https://[fc00::1]/webhook",
            "https://[fe80::1]/webhook",
            "https://[ff02::1]/webhook",
            "https://user:pass@public.example/webhook",
            "https://2130706433/webhook",
            "https://0x7f000001/webhook",
            "https://0177.0.0.1/webhook",
            "https://localhost/webhook",
            "https://mixed.example/webhook",
            "https://ipv4mapped.example/webhook",
            "https://public.example/webhook#frag"
    })
    void prodValidatorRejectsBlockedTargets(String url) {
        assertThatThrownBy(() -> prodValidator.validateRegistrationUrl(url))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void prodValidatorAcceptsPublicHttpsUrl() throws Exception {
        List<InetAddress> addrs = prodValidator.resolveAndValidateForUrl("https://public.example/webhooks");
        assertThat(addrs).hasSize(1);
        assertThat(addrs.getFirst().getHostAddress()).isEqualTo("93.184.216.34");
    }

    @Test
    void devValidatorAllowsHttpLoopbackOnly() throws Exception {
        SsrfValidator devValidator = new SsrfValidator(true, host -> List.of(InetAddress.getByName("127.0.0.1")));
        assertThat(devValidator.resolveAndValidateForUrl("http://127.0.0.1:8080/receiver/webhook")).hasSize(1);
        assertThat(devValidator.resolveAndValidateForUrl("http://[::1]:8080/receiver/webhook")).hasSize(1);

        assertThatThrownBy(() -> devValidator.validateRegistrationUrl("http://10.0.0.1:8080/hook"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> devValidator.validateRegistrationUrl("http://0.0.0.0:8080/hook"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> devValidator.validateRegistrationUrl("http://169.254.169.254/latest/meta-data/"))
                .isInstanceOf(SsrfBlockedException.class);
        assertThatThrownBy(() -> devValidator.validateRegistrationUrl("http://[::ffff:127.0.0.1]:8080/hook"))
                .isInstanceOf(SsrfBlockedException.class);
    }

    @Test
    void httpClientDoesNotFollowRedirectsToLoopbackOrPrivateIp() throws Exception {
        AtomicBoolean privateTargetHit = new AtomicBoolean(false);
        HttpServer target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        target.createContext("/secret", exchange -> {
            privateTargetHit.set(true);
            byte[] resp = "should-not-be-reached".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        target.start();

        HttpServer redirector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int targetPort = target.getAddress().getPort();
        redirector.createContext("/redir", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + targetPort + "/secret");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        redirector.start();

        try {
            SsrfValidator devValidator = new SsrfValidator(true, host -> List.of(InetAddress.getByName("127.0.0.1")));
            AppProperties props = new AppProperties();
            WebhookHttpClient client = new WebhookHttpClient(devValidator, props);

            String url = "http://127.0.0.1:" + redirector.getAddress().getPort() + "/redir";
            long ts = Instant.now().getEpochSecond();
            var result = client.sendWebhook(url, "evt-1", ts, "{\"ok\":true}",
                    WebhookSigner.sign("evt-1", ts, "{\"ok\":true}", "whsec_test"));

            assertThat(result.outcome()).isEqualTo(WebhookHttpClient.Outcome.FAILURE);
            assertThat(result.httpStatus()).isEqualTo(302);
            assertThat(privateTargetHit).isFalse();

            // Also confirm prod client blocks loopback at send time with SSRF_BLOCKED
            WebhookHttpClient prodClient = new WebhookHttpClient(prodValidator, props);
            var blocked = prodClient.sendWebhook(url, "evt-1", ts, "{\"ok\":true}",
                    WebhookSigner.sign("evt-1", ts, "{\"ok\":true}", "whsec_test"));
            assertThat(blocked.outcome()).isEqualTo(WebhookHttpClient.Outcome.SSRF_BLOCKED);
        } finally {
            redirector.stop(0);
            target.stop(0);
        }
    }

    @Test
    void hmacVerificationDetectsTamperingAndExpiry() {
        Instant now = Instant.ofEpochSecond(1_700_000_000L);
        long freshTs = now.getEpochSecond() - 60;
        long expiredTs = now.getEpochSecond() - 301;
        long futureExpiredTs = now.getEpochSecond() + 301;
        String eventId = "evt-123";
        String body = "{\"order_id\":\"ord_1\"}";
        String secret = "whsec_supersecret";

        String validSig = WebhookSigner.sign(eventId, freshTs, body, secret);
        assertThat(validSig).startsWith("v1=").matches("^v1=[0-9a-f]{64}$");
        assertThat(WebhookSigner.verify(eventId, Long.toString(freshTs), body, validSig, secret, 300, now)).isTrue();

        // Tampered payload
        assertThat(WebhookSigner.verify(eventId, Long.toString(freshTs), "{\"order_id\":\"ord_2\"}", validSig, secret, 300, now)).isFalse();
        // Tampered signature
        String tamperedSig = validSig.substring(0, validSig.length() - 1) + (validSig.endsWith("0") ? "1" : "0");
        assertThat(WebhookSigner.verify(eventId, Long.toString(freshTs), body, tamperedSig, secret, 300, now)).isFalse();
        // Wrong secret
        assertThat(WebhookSigner.verify(eventId, Long.toString(freshTs), body, validSig, "whsec_other", 300, now)).isFalse();
        // Expired timestamp
        String expiredSig = WebhookSigner.sign(eventId, expiredTs, body, secret);
        assertThat(WebhookSigner.verify(eventId, Long.toString(expiredTs), body, expiredSig, secret, 300, now)).isFalse();
        // Future expired timestamp
        String futureSig = WebhookSigner.sign(eventId, futureExpiredTs, body, secret);
        assertThat(WebhookSigner.verify(eventId, Long.toString(futureExpiredTs), body, futureSig, secret, 300, now)).isFalse();
    }
}
