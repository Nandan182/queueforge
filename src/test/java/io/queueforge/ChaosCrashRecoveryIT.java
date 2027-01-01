package io.queueforge;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCrypt;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class ChaosCrashRecoveryIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    @Test
    void sigkillDuringSlowDeliveryRecoversAllEventsAcrossWorkerJvmsWithReceiverDedup() throws Exception {
        Path jarPath = Path.of("target", "queueforge-0.1.0-SNAPSHOT.jar").toAbsolutePath();
        assertThat(jarPath)
                .as("Packaged JAR must exist before running chaos integration test")
                .exists();

        byte[] masterBytes = new byte[32];
        new SecureRandom().nextBytes(masterBytes);
        String masterKey = Base64.getEncoder().encodeToString(masterBytes);
        String adminHash = BCrypt.hashpw("chaos-unused-admin-pw", BCrypt.gensalt(4));

        int apiPort = findFreePort();
        int receiverPort = findFreePort();

        List<Process> spawned = new ArrayList<>();
        try (PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine")
                .withDatabaseName("queueforge_chaos")
                .withUsername("queueforge")
                .withPassword("queueforge_chaos_pw")) {
            postgres.start();

            Map<String, String> baseEnv = Map.of(
                    "DATABASE_URL", postgres.getJdbcUrl(),
                    "DATABASE_USERNAME", postgres.getUsername(),
                    "DATABASE_PASSWORD", postgres.getPassword(),
                    "QUEUEFORGE_MASTER_KEY", masterKey,
                    "QUEUEFORGE_ADMIN_PASSWORD_HASH", adminHash
            );

            // 1. Create API key using real CLI JVM (runs Flyway migrations on Postgres 16)
            String apiKey = runCliCreateKey(jarPath, baseEnv, "chaos-tenant");
            assertThat(apiKey).startsWith("qf_live_");

            // 2. Start separate API JVM and Demo Receiver JVM
            Process apiProc = startJvm(jarPath, baseEnv, List.of(
                    "--app.role=api",
                    "--spring.profiles.active=dev",
                    "--server.port=" + apiPort
            ), new CopyOnWriteArrayList<>());
            spawned.add(apiProc);

            Process rxProc = startJvm(jarPath, baseEnv, List.of(
                    "--app.role=receiver",
                    "--spring.profiles.active=dev",
                    "--server.port=" + receiverPort
            ), new CopyOnWriteArrayList<>());
            spawned.add(rxProc);

            waitForApiReady("http://127.0.0.1:" + apiPort + "/api/v1/endpoints", apiKey, apiProc);
            waitForReceiverReady("http://127.0.0.1:" + receiverPort + "/receiver/status", rxProc);

            // 3. Register webhook endpoint pointing to Demo Receiver
            String createEpBody = MAPPER.writeValueAsString(Map.of(
                    "url", "http://127.0.0.1:" + receiverPort + "/receiver/webhook",
                    "description", "chaos-receiver",
                    "event_types", List.of("chaos.order")
            ));
            HttpResponse<String> epResp = sendJson(
                    "POST", "http://127.0.0.1:" + apiPort + "/api/v1/endpoints",
                    apiKey, null, createEpBody
            );
            assertThat(epResp.statusCode()).isEqualTo(201);
            String endpointSecret = MAPPER.readTree(epResp.body()).get("secret").asText();
            assertThat(endpointSecret).startsWith("whsec_");

            // 4. Switch Demo Receiver to SLOW mode (18000ms delay > 2000ms lease; stays blocked past Worker B startup)
            HttpResponse<String> slowResp = sendJson(
                    "POST", "http://127.0.0.1:" + receiverPort + "/receiver/mode",
                    null, null, MAPPER.writeValueAsString(Map.of(
                            "mode", "SLOW",
                            "delay_ms", 18000,
                            "signing_secret", endpointSecret
                    ))
            );
            assertThat(slowResp.statusCode()).isEqualTo(200);

            // 5. Start Worker A JVM and enqueue 4 events so Worker A holds 4 IN_FLIGHT leases
            List<String> workerALogs = new CopyOnWriteArrayList<>();
            Process workerA = startJvm(jarPath, baseEnv, List.of(
                    "--app.role=worker",
                    "--spring.profiles.active=dev",
                    "--app.worker.concurrency=4",
                    "--app.worker.lease-millis=2000",
                    "--app.worker.poll-interval-ms=100",
                    "--app.worker.base-retry-delay-ms=100",
                    "--app.worker.max-retry-delay-ms=500",
                    "--app.worker.read-timeout-ms=20000"
            ), workerALogs);
            spawned.add(workerA);
            waitForLogLine(workerALogs, "Worker engine started", workerA, 30);

            int initialEvents = 4;
            int totalEvents = 12;
            for (int i = 0; i < initialEvents; i++) {
                enqueueEvent(apiPort, apiKey, "chaos-evt-" + i, i);
            }

            List<LeaseSnapshot> workerALeases = waitForInFlightLeases(postgres, initialEvents, 20);
            Set<String> workerAIds = workerALeases.stream().map(LeaseSnapshot::workerId).collect(Collectors.toSet());
            assertThat(workerAIds).hasSize(1);
            String workerAId = workerAIds.iterator().next();
            Set<UUID> workerATokens = workerALeases.stream().map(LeaseSnapshot::leaseToken).collect(Collectors.toSet());
            Set<UUID> workerADeliveries = workerALeases.stream().map(LeaseSnapshot::deliveryId).collect(Collectors.toSet());

            // 6. Start Worker B JVM (also running before kill) and enqueue 8 more events
            List<String> workerBLogs = new CopyOnWriteArrayList<>();
            Process workerB = startJvm(jarPath, baseEnv, List.of(
                    "--app.role=worker",
                    "--spring.profiles.active=dev",
                    "--app.worker.concurrency=4",
                    "--app.worker.lease-millis=2000",
                    "--app.worker.poll-interval-ms=100",
                    "--app.worker.base-retry-delay-ms=100",
                    "--app.worker.max-retry-delay-ms=500",
                    "--app.worker.read-timeout-ms=20000"
            ), workerBLogs);
            spawned.add(workerB);
            waitForLogLine(workerBLogs, "Worker engine started", workerB, 30);

            for (int i = initialEvents; i < totalEvents; i++) {
                enqueueEvent(apiPort, apiKey, "chaos-evt-" + i, i);
            }

            // Confirm Worker A still holds its IN_FLIGHT leases right before SIGKILL
            List<LeaseSnapshot> preKillLeases = queryWorkerInFlightLeases(postgres, workerAId);
            assertThat(preKillLeases)
                    .as("Worker A must still hold IN_FLIGHT leases via heartbeat before SIGKILL")
                    .hasSize(initialEvents);

            // 7. SIGKILL Worker A (destroyForcibly)
            long killTimeMs = System.currentTimeMillis();
            workerA.destroyForcibly();
            assertThat(workerA.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(workerA.isAlive()).isFalse();

            // 8. Switch Demo Receiver to SUCCEED mode
            HttpResponse<String> okMode = sendJson(
                    "POST", "http://127.0.0.1:" + receiverPort + "/receiver/mode",
                    null, null, MAPPER.writeValueAsString(Map.of(
                            "mode", "SUCCEED",
                            "signing_secret", endpointSecret
                    ))
            );
            assertThat(okMode.statusCode()).isEqualTo(200);

            // 9. Wait for Worker B to reclaim expired leases and deliver all 12 events
            waitForAllDelivered(postgres, totalEvents, 45);
            long recoveryElapsedMs = System.currentTimeMillis() - killTimeMs;

            // 10. Assert recovery invariants in PostgreSQL and Demo Receiver
            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT count(*) FROM deliveries WHERE status = 'DELIVERED'");
                     ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    assertThat(rs.getInt(1)).isEqualTo(totalEvents);
                }

                // Every delivery originally held by SIGKILLed Worker A must have been reclaimed with a fresh lease_token
                try (PreparedStatement ps = conn.prepareStatement("""
                        SELECT delivery_id, lease_token, http_status
                        FROM delivery_attempts
                        WHERE http_status = 200
                        """);
                     ResultSet rs = ps.executeQuery()) {
                    int reclaimedCount = 0;
                    while (rs.next()) {
                        UUID dId = rs.getObject("delivery_id", UUID.class);
                        UUID token = rs.getObject("lease_token", UUID.class);
                        if (workerADeliveries.contains(dId)) {
                            assertThat(workerATokens).doesNotContain(token);
                            reclaimedCount++;
                        }
                    }
                    assertThat(reclaimedCount)
                            .as("All Worker A IN_FLIGHT deliveries must be completed by Worker B with new lease tokens")
                            .isGreaterThanOrEqualTo(initialEvents);
                }
            }

            // Wait for any orphaned SLOW receiver requests from SIGKILLed Worker A to wake up and finish dedup accounting
            JsonNode rxStatus = null;
            int uniqueEvents = 0;
            int totalRequests = 0;
            int duplicateRequests = 0;
            int rejectedRequests = 0;
            long dedupDeadline = System.currentTimeMillis() + 25_000L;
            while (System.currentTimeMillis() < dedupDeadline) {
                rxStatus = MAPPER.readTree(HTTP.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + receiverPort + "/receiver/status"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                ).body());
                uniqueEvents = rxStatus.get("unique_events").asInt();
                totalRequests = rxStatus.get("total_requests").asInt();
                duplicateRequests = rxStatus.get("duplicate_requests").asInt();
                rejectedRequests = rxStatus.get("rejected_requests").asInt();
                if (uniqueEvents == totalEvents && duplicateRequests == totalRequests - totalEvents) {
                    break;
                }
                Thread.sleep(250);
            }

            assertThat(uniqueEvents).isEqualTo(totalEvents);
            assertThat(rejectedRequests).isZero();
            assertThat(totalRequests).isGreaterThanOrEqualTo(totalEvents);
            assertThat(duplicateRequests).isEqualTo(totalRequests - totalEvents);

            System.out.printf(
                    "CHAOS_RESULT workerA=%s killedLeases=%d totalEvents=%d uniqueEvents=%d totalHttpRequests=%d dedupedDuplicates=%d rejected=%d recoveryElapsedMs=%d%n",
                    workerAId, initialEvents, totalEvents, uniqueEvents, totalRequests, duplicateRequests, rejectedRequests, recoveryElapsedMs
            );
        } finally {
            for (Process p : spawned) {
                if (p.isAlive()) {
                    p.destroyForcibly();
                    p.waitFor(5, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static String runCliCreateKey(Path jarPath, Map<String, String> env, String keyName) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                javaBinary(), "-jar", jarPath.toString(),
                "--app.cli=create-api-key",
                "--app.key-name=" + keyName
        );
        pb.environment().putAll(env);
        pb.redirectErrorStream(false);
        Process p = pb.start();
        String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        String stderr = new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        assertThat(p.waitFor(30, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).as("CLI stderr: " + stderr).isZero();
        return stdout;
    }

    private static Process startJvm(
            Path jarPath,
            Map<String, String> env,
            List<String> appArgs,
            List<String> logBuffer
    ) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBinary());
        cmd.add("-Xmx256m");
        cmd.add("-jar");
        cmd.add(jarPath.toString());
        cmd.addAll(appArgs);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.environment().putAll(env);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        Thread reader = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    logBuffer.add(line);
                }
            } catch (IOException ignored) {
                // Process terminated
            }
        }, "jvm-log-reader-" + process.pid());
        reader.setDaemon(true);
        reader.start();
        return process;
    }

    private static void enqueueEvent(int apiPort, String apiKey, String idemKey, int idx) throws Exception {
        String body = MAPPER.writeValueAsString(Map.of(
                "event_type", "chaos.order",
                "payload", Map.of("index", idx, "kind", "sigkill-test")
        ));
        HttpResponse<String> resp = sendJson(
                "POST", "http://127.0.0.1:" + apiPort + "/api/v1/events",
                apiKey, idemKey, body
        );
        assertThat(resp.statusCode()).isEqualTo(201);
    }

    private static HttpResponse<String> sendJson(
            String method,
            String url,
            String bearerKey,
            String idempotencyKey,
            String body
    ) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json");
        if (bearerKey != null) {
            builder.header("Authorization", "Bearer " + bearerKey);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void waitForApiReady(String url, String apiKey, Process proc) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                throw new AssertionError("API JVM exited early with code " + proc.exitValue());
            }
            try {
                HttpResponse<String> resp = HTTP.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .header("Authorization", "Bearer " + apiKey)
                                .timeout(Duration.ofSeconds(2))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                if (resp.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
                // Retry until ready
            }
            Thread.sleep(200);
        }
        throw new AssertionError("API JVM did not become ready in time");
    }

    private static void waitForReceiverReady(String url, Process proc) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                throw new AssertionError("Receiver JVM exited early with code " + proc.exitValue());
            }
            try {
                HttpResponse<String> resp = HTTP.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .timeout(Duration.ofSeconds(2))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                if (resp.statusCode() == 200) {
                    return;
                }
            } catch (Exception ignored) {
                // Retry until ready
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Receiver JVM did not become ready in time");
    }

    private static void waitForLogLine(List<String> logs, String needle, Process proc, int timeoutSec) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive()) {
                throw new AssertionError("Worker JVM exited early: " + String.join("\n", logs));
            }
            if (logs.stream().anyMatch(line -> line.contains(needle))) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for log line '" + needle + "': " + String.join("\n", logs));
    }

    private static List<LeaseSnapshot> waitForInFlightLeases(
            PostgreSQLContainer<?> postgres, int expected, int timeoutSec
    ) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            List<LeaseSnapshot> leases = queryWorkerInFlightLeases(postgres, null);
            if (leases.size() == expected) {
                return leases;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Timed out waiting for " + expected + " IN_FLIGHT leases");
    }

    private static List<LeaseSnapshot> queryWorkerInFlightLeases(
            PostgreSQLContainer<?> postgres, String filterWorkerId
    ) throws Exception {
        String sql = filterWorkerId == null
                ? "SELECT id, lease_token, worker_id FROM deliveries WHERE status = 'IN_FLIGHT' AND lease_token IS NOT NULL"
                : "SELECT id, lease_token, worker_id FROM deliveries WHERE status = 'IN_FLIGHT' AND worker_id = ?";
        List<LeaseSnapshot> out = new ArrayList<>();
        try (Connection conn = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             PreparedStatement ps = conn.prepareStatement(sql)) {
            if (filterWorkerId != null) {
                ps.setString(1, filterWorkerId);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    out.add(new LeaseSnapshot(
                            rs.getObject("id", UUID.class),
                            rs.getObject("lease_token", UUID.class),
                            rs.getString("worker_id")
                    ));
                }
            }
        }
        return out;
    }

    private static void waitForAllDelivered(PostgreSQLContainer<?> postgres, int expected, int timeoutSec) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutSec * 1000L;
        while (System.currentTimeMillis() < deadline) {
            try (Connection conn = DriverManager.getConnection(
                    postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                 PreparedStatement ps = conn.prepareStatement(
                         "SELECT count(*) FROM deliveries WHERE status = 'DELIVERED'");
                 ResultSet rs = ps.executeQuery()) {
                rs.next();
                if (rs.getInt(1) == expected) {
                    return;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Timed out waiting for " + expected + " DELIVERED rows after SIGKILL");
    }

    private static String javaBinary() {
        Path javaHomeBin = Path.of(System.getProperty("java.home"), "bin", "java");
        if (Files.exists(javaHomeBin)) {
            return javaHomeBin.toString();
        }
        return "java";
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket ss = new ServerSocket(0)) {
            return ss.getLocalPort();
        }
    }

    private record LeaseSnapshot(UUID deliveryId, UUID leaseToken, String workerId) {
    }
}
