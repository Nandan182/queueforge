package io.queueforge;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.queueforge.cli.ApiKeyCliRunner;
import io.queueforge.config.AppProperties;
import io.queueforge.crypto.CryptoUtil;
import io.queueforge.service.ApiKeyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.worker.enabled=false",
                "app.role=api"
        }
)
@AutoConfigureTestRestTemplate
@ActiveProfiles({"test", "dev"})
class ApiAndMultiTenancyIntegrationTest extends PostgresTestBase {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private String keyA;
    private UUID keyAId;
    private String keyB;
    private UUID keyBId;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE delivery_attempts, deliveries, events, idempotency_keys, endpoints, api_keys CASCADE");
        var createdA = apiKeyService.createApiKey("tenant-a");
        var createdB = apiKeyService.createApiKey("tenant-b");
        keyA = createdA.rawKey();
        keyAId = createdA.id();
        keyB = createdB.rawKey();
        keyBId = createdB.id();
    }

    @Test
    void cliCreatesApiKeyPrintsOnceStoresHashOnlyAndAuthenticates() throws Exception {
        AppProperties props = new AppProperties();
        props.setCli("create-api-key");
        props.setKeyName("cli-test-key");
        ApiKeyCliRunner runner = new ApiKeyCliRunner(props, apiKeyService);

        PrintStream origOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            runner.run(new DefaultApplicationArguments());
        } finally {
            System.setOut(origOut);
        }

        assertThat(runner.getExitCode()).isZero();
        String printedKey = captured.toString(StandardCharsets.UTF_8).trim();
        assertThat(printedKey).startsWith("qf_live_");

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT key_prefix, key_hash, active FROM api_keys WHERE name = 'cli-test-key'"
        );
        assertThat(row.get("key_hash")).isEqualTo(CryptoUtil.sha256Hex(printedKey));
        assertThat(row.get("key_hash")).isNotEqualTo(printedKey);
        assertThat(printedKey).startsWith((String) row.get("key_prefix"));
        assertThat(row.get("active")).isEqualTo(true);

        // Authenticates cleanly
        ResponseEntity<String> okResp = rest.exchange(
                baseUrl("/api/v1/endpoints"),
                HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(printedKey)),
                String.class
        );
        assertThat(okResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Missing or wrong bearer key rejected with 401
        assertThat(rest.getForEntity(baseUrl("/api/v1/endpoints"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.exchange(
                baseUrl("/api/v1/endpoints"),
                HttpMethod.GET,
                new HttpEntity<>(bearerHeaders("qf_live_invalid")),
                String.class
        ).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void tenantIsolationBlocksCrossTenantReadsUpdatesDeletesRotationsReplaysAndFanOut() throws Exception {
        // Register an endpoint for Tenant B
        String endpointBJson = createEndpoint(keyB, "http://127.0.0.1:9999/b", List.of("order.created"));
        JsonNode epB = objectMapper.readTree(endpointBJson);
        String epBId = epB.get("endpoint").get("id").asText();
        String secretB = epB.get("secret").asText();
        assertThat(secretB).startsWith("whsec_");

        // Secret is NOT leaked in GET /endpoints/{id}
        String getEpB = rest.exchange(
                baseUrl("/api/v1/endpoints/" + epBId),
                HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(keyB)),
                String.class
        ).getBody();
        assertThat(getEpB).doesNotContain(secretB);

        // Tenant A registers an event -> must NOT fan out to Tenant B's endpoint
        ResponseEntity<String> evtA = postEvent(keyA, "iso-1", "{\"event_type\":\"order.created\",\"payload\":{\"n\":1}}");
        assertThat(evtA.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(objectMapper.readTree(evtA.getBody()).get("deliveries_created").asInt()).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM deliveries WHERE endpoint_id = ?", Integer.class, UUID.fromString(epBId)))
                .isZero();

        // Tenant B triggers an event -> creates 1 delivery for B
        ResponseEntity<String> evtB = postEvent(keyB, "iso-b-1", "{\"event_type\":\"order.created\",\"payload\":{\"n\":2}}");
        assertThat(evtB.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(objectMapper.readTree(evtB.getBody()).get("deliveries_created").asInt()).isEqualTo(1);
        UUID deliveryBId = jdbcTemplate.queryForObject(
                "SELECT id FROM deliveries WHERE api_key_id = ?", UUID.class, keyBId
        );
        // Mark B delivery as DEAD_LETTER so replay attempt truly tests ownership (not 409)
        jdbcTemplate.update("UPDATE deliveries SET status = 'DEAD_LETTER' WHERE id = ?", deliveryBId);
        byte[] secretHashBefore = jdbcTemplate.queryForObject(
                "SELECT encrypted_secret FROM endpoints WHERE id = ?", byte[].class, UUID.fromString(epBId)
        );

        // Tenant A list endpoints & deliveries must be empty
        assertThat(objectMapper.readTree(rest.exchange(
                baseUrl("/api/v1/endpoints"), HttpMethod.GET, new HttpEntity<>(bearerHeaders(keyA)), String.class
        ).getBody())).isEmpty();
        assertThat(objectMapper.readTree(rest.exchange(
                baseUrl("/api/v1/deliveries"), HttpMethod.GET, new HttpEntity<>(bearerHeaders(keyA)), String.class
        ).getBody())).isEmpty();

        // All cross-tenant ID lookups return 404 (never 403)
        assertThat(rest.exchange(baseUrl("/api/v1/endpoints/" + epBId), HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(keyA)), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        HttpClient jdkClient = HttpClient.newHttpClient();
        HttpResponse<String> patchResp = jdkClient.send(
                HttpRequest.newBuilder(URI.create(baseUrl("/api/v1/endpoints/" + epBId)))
                        .header("Authorization", "Bearer " + keyA)
                        .header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"description\":\"hijack\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertThat(patchResp.statusCode()).isEqualTo(404);
        assertThat(rest.exchange(baseUrl("/api/v1/endpoints/" + epBId + "/rotate-secret"), HttpMethod.POST,
                new HttpEntity<>(bearerHeaders(keyA)), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.exchange(baseUrl("/api/v1/endpoints/" + epBId), HttpMethod.DELETE,
                new HttpEntity<>(bearerHeaders(keyA)), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.exchange(baseUrl("/api/v1/deliveries/" + deliveryBId), HttpMethod.GET,
                new HttpEntity<>(bearerHeaders(keyA)), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.exchange(baseUrl("/api/v1/deliveries/" + deliveryBId + "/replay"), HttpMethod.POST,
                new HttpEntity<>(bearerHeaders(keyA)), String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // Confirm none of Tenant A's blocked cross-tenant calls mutated Tenant B's state
        Map<String, Object> epBAfter = jdbcTemplate.queryForMap(
                "SELECT active, description, encrypted_secret FROM endpoints WHERE id = ?", UUID.fromString(epBId)
        );
        assertThat(epBAfter.get("active")).isEqualTo(true);
        assertThat(epBAfter.get("description")).isEqualTo("test endpoint");
        assertThat((byte[]) epBAfter.get("encrypted_secret")).isEqualTo(secretHashBefore);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM deliveries WHERE id = ?", String.class, deliveryBId
        )).isEqualTo("DEAD_LETTER");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM deliveries WHERE endpoint_id = ?", Integer.class, UUID.fromString(epBId)
        )).isEqualTo(1);

        // Tenant B can rotate its own secret and gets a new secret once
        ResponseEntity<String> rotated = rest.exchange(
                baseUrl("/api/v1/endpoints/" + epBId + "/rotate-secret"),
                HttpMethod.POST,
                new HttpEntity<>(bearerHeaders(keyB)),
                String.class
        );
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String newSecretB = objectMapper.readTree(rotated.getBody()).get("secret").asText();
        assertThat(newSecretB).startsWith("whsec_").isNotEqualTo(secretB);

        // SSRF URL rejected with 400 on POST and PATCH even under dev profile
        for (String badUrl : List.of(
                "http://10.0.0.1/hook",
                "https://169.254.169.254/latest/meta-data/",
                "https://[::ffff:127.0.0.1]/hook",
                "https://[64:ff9b::169.254.169.254]/hook"
        )) {
            ResponseEntity<String> badCreate = rest.exchange(
                    baseUrl("/api/v1/endpoints"),
                    HttpMethod.POST,
                    new HttpEntity<>(objectMapper.writeValueAsString(Map.of("url", badUrl)), bearerJsonHeaders(keyB)),
                    String.class
            );
            assertThat(badCreate.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

            HttpResponse<String> badPatch = jdkClient.send(
                    HttpRequest.newBuilder(URI.create(baseUrl("/api/v1/endpoints/" + epBId)))
                            .header("Authorization", "Bearer " + keyB)
                            .header("Content-Type", "application/json")
                            .method("PATCH", HttpRequest.BodyPublishers.ofString(
                                    objectMapper.writeValueAsString(Map.of("url", badUrl))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString()
            );
            assertThat(badPatch.statusCode()).isEqualTo(400);
        }
    }

    @Test
    void hundredConcurrentDuplicatesProduceSingleEventAndSingleDeliveryWithNoConflicts() throws Exception {
        createEndpoint(keyA, "http://127.0.0.1:9999/ep1", List.of("order.created"));
        createEndpoint(keyA, "http://127.0.0.1:9999/ep2", List.of("*"));
        createEndpoint(keyA, "http://127.0.0.1:9999/ep3", List.of("user.deleted")); // non-matching

        int total = 100;
        String body = "{\"event_type\":\"order.created\",\"payload\":{\"order_id\":\"ord-100\",\"amount\":42}}";
        ExecutorService pool = Executors.newFixedThreadPool(total);
        CountDownLatch ready = new CountDownLatch(total);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();

        for (int i = 0; i < total; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                go.await(10, TimeUnit.SECONDS);
                return postEvent(keyA, "hammer-key-1", body);
            }));
        }

        assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
        go.countDown();

        Set<String> bodies = new HashSet<>();
        for (Future<ResponseEntity<String>> f : futures) {
            ResponseEntity<String> r = f.get(30, TimeUnit.SECONDS);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
            bodies.add(r.getBody());
        }
        pool.shutdownNow();

        assertThat(bodies).hasSize(1);
        JsonNode resp = objectMapper.readTree(bodies.iterator().next());
        assertThat(resp.get("deliveries_created").asInt()).isEqualTo(2);

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM events WHERE api_key_id = ?", Integer.class, keyAId))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM deliveries WHERE api_key_id = ?", Integer.class, keyAId))
                .isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM idempotency_keys WHERE response_status = 0", Integer.class))
                .isZero();

        // Reordered JSON keys with same event_type and same key replays identical response
        String reordered = "{\"event_type\":\"order.created\",\"payload\":{\"amount\":42,\"order_id\":\"ord-100\"}}";
        ResponseEntity<String> replay = postEvent(keyA, "hammer-key-1", reordered);
        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(replay.getBody()).isEqualTo(bodies.iterator().next());

        // Same key + different payload -> 409
        ResponseEntity<String> diffPayload = postEvent(keyA, "hammer-key-1",
                "{\"event_type\":\"order.created\",\"payload\":{\"order_id\":\"ord-999\",\"amount\":42}}");
        assertThat(diffPayload.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Same key + different event_type -> 409
        ResponseEntity<String> diffType = postEvent(keyA, "hammer-key-1",
                "{\"event_type\":\"order.updated\",\"payload\":{\"order_id\":\"ord-100\",\"amount\":42}}");
        assertThat(diffType.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Missing Idempotency-Key -> 400
        HttpHeaders noKey = bearerJsonHeaders(keyA);
        assertThat(rest.exchange(baseUrl("/api/v1/events"), HttpMethod.POST, new HttpEntity<>(body, noKey), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void enforces64KbPayloadLimitAndChunkedEnvelopeLimit() throws Exception {
        // Exact 65,536-byte payload: {"d":"<65528 'a' chars>"} -> 8 + 65528 = 65536
        String exactData = "a".repeat(65_536 - 8);
        String exactBody = "{\"event_type\":\"size.test\",\"payload\":{\"d\":\"" + exactData + "\"}}";
        assertThat(postEvent(keyA, "size-ok", exactBody).getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // 65,537-byte payload -> 413 Payload Too Large
        String overData = "a".repeat(65_537 - 8);
        String overBody = "{\"event_type\":\"size.test\",\"payload\":{\"d\":\"" + overData + "\"}}";
        assertThat(postEvent(keyA, "size-over", overBody).getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);

        // Chunked request > 72 KB envelope (no Content-Length header) -> 413
        HttpURLConnection conn = (HttpURLConnection) URI.create(baseUrl("/api/v1/events")).toURL().openConnection();
        conn.setRequestMethod("POST");
        conn.setChunkedStreamingMode(4096);
        conn.setDoOutput(true);
        conn.setRequestProperty("Authorization", "Bearer " + keyA);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Idempotency-Key", "chunked-over");
        String huge = "{\"event_type\":\"size.test\",\"payload\":{\"d\":\"" + "x".repeat(80_000) + "\"}}";
        try (OutputStream os = conn.getOutputStream()) {
            os.write(huge.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Server may close stream early once limit is hit
        }
        assertThat(conn.getResponseCode()).isEqualTo(413);
        conn.disconnect();
    }

    @Test
    void endpointSoftDeleteDeadLettersPendingPreventsFanOutAndRejectsReplay() throws Exception {
        String epJson = createEndpoint(keyA, "http://127.0.0.1:9999/softdel", List.of());
        String epId = objectMapper.readTree(epJson).get("endpoint").get("id").asText();

        assertThat(postEvent(keyA, "sd-1", "{\"event_type\":\"invoice.sent\",\"payload\":{\"id\":1}}").getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        UUID deliveryId = jdbcTemplate.queryForObject(
                "SELECT id FROM deliveries WHERE endpoint_id = ?", UUID.class, UUID.fromString(epId)
        );

        ResponseEntity<String> delResp = rest.exchange(
                baseUrl("/api/v1/endpoints/" + epId),
                HttpMethod.DELETE,
                new HttpEntity<>(bearerHeaders(keyA)),
                String.class
        );
        assertThat(delResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode delNode = objectMapper.readTree(delResp.getBody());
        assertThat(delNode.get("active").asBoolean()).isFalse();
        assertThat(delNode.get("dead_lettered_deliveries").asInt()).isEqualTo(1);

        Map<String, Object> deliveryRow = jdbcTemplate.queryForMap(
                "SELECT status, last_error FROM deliveries WHERE id = ?", deliveryId
        );
        assertThat(deliveryRow.get("status")).isEqualTo("DEAD_LETTER");
        assertThat(deliveryRow.get("last_error")).isEqualTo("Endpoint deactivated");

        // Future event does not fan out to deactivated endpoint
        ResponseEntity<String> evt2 = postEvent(keyA, "sd-2", "{\"event_type\":\"invoice.sent\",\"payload\":{\"id\":2}}");
        assertThat(objectMapper.readTree(evt2.getBody()).get("deliveries_created").asInt()).isZero();

        // Replay rejected with 409 Conflict
        assertThat(rest.exchange(
                baseUrl("/api/v1/deliveries/" + deliveryId + "/replay"),
                HttpMethod.POST,
                new HttpEntity<>(bearerHeaders(keyA)),
                String.class
        ).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    private String createEndpoint(String apiKey, String url, List<String> eventTypes) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of(
                "url", url,
                "description", "test endpoint",
                "event_types", eventTypes
        ));
        ResponseEntity<String> resp = rest.exchange(
                baseUrl("/api/v1/endpoints"),
                HttpMethod.POST,
                new HttpEntity<>(body, bearerJsonHeaders(apiKey)),
                String.class
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return resp.getBody();
    }

    private ResponseEntity<String> postEvent(String apiKey, String idempotencyKey, String body) {
        HttpHeaders headers = bearerJsonHeaders(apiKey);
        headers.set("Idempotency-Key", idempotencyKey);
        return rest.exchange(baseUrl("/api/v1/events"), HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private HttpHeaders bearerHeaders(String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(apiKey);
        return headers;
    }

    private HttpHeaders bearerJsonHeaders(String apiKey) {
        HttpHeaders headers = bearerHeaders(apiKey);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }

    private String baseUrl(String path) {
        return "http://localhost:" + port + path;
    }
}
