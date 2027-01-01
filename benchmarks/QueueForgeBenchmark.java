import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Standalone Java 21 load harness for QueueForge Stage 2 benchmarks.
 * Reads API key from QUEUEFORGE_BENCH_API_KEY env var so secrets are never passed on argv.
 *
 * Usage:
 *   java benchmarks/QueueForgeBenchmark.java <distinct|duplicate> <eventsUrl> <totalRequests> <concurrency> [idempotencyKey]
 */
public class QueueForgeBenchmark {

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.err.println("Usage: QueueForgeBenchmark <distinct|duplicate> <eventsUrl> <totalRequests> <concurrency> [idempotencyKey]");
            System.exit(2);
        }
        String mode = args[0];
        String url = args[1];
        int total = Integer.parseInt(args[2]);
        int concurrency = Integer.parseInt(args[3]);
        String fixedKey = args.length >= 5 ? args[4] : "bench-dup-key";
        String apiKey = System.getenv("QUEUEFORGE_BENCH_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            System.err.println("QUEUEFORGE_BENCH_API_KEY env var is required");
            System.exit(2);
        }

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();

        String payloadTemplate = "{\"event_type\":\"bench.order\",\"payload\":{\"item\":\"widget\",\"qty\":1,\"source\":\"load-test\",\"seq\":%d}}";
        String fixedPayload = String.format(payloadTemplate, 1);

        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        AtomicInteger counter = new AtomicInteger(0);
        AtomicInteger okCount = new AtomicInteger(0);
        AtomicInteger errCount = new AtomicInteger(0);
        List<Long> latenciesNanos = java.util.Collections.synchronizedList(new ArrayList<>(total));

        long startWall = System.nanoTime();
        List<Callable<Void>> tasks = new ArrayList<>(concurrency);
        for (int t = 0; t < concurrency; t++) {
            tasks.add(() -> {
                while (true) {
                    int idx = counter.getAndIncrement();
                    if (idx >= total) {
                        return null;
                    }
                    String idemKey = "duplicate".equals(mode) ? fixedKey : (fixedKey + "-" + idx);
                    String body = "duplicate".equals(mode) ? fixedPayload : String.format(payloadTemplate, idx);
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                            .timeout(Duration.ofSeconds(15))
                            .header("Authorization", "Bearer " + apiKey)
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", idemKey)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    long t0 = System.nanoTime();
                    try {
                        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
                        long dt = System.nanoTime() - t0;
                        latenciesNanos.add(dt);
                        if (resp.statusCode() == 201) {
                            okCount.incrementAndGet();
                        } else {
                            errCount.incrementAndGet();
                        }
                    } catch (Exception e) {
                        latenciesNanos.add(System.nanoTime() - t0);
                        errCount.incrementAndGet();
                    }
                }
            });
        }

        List<Future<Void>> futures = pool.invokeAll(tasks);
        for (Future<Void> f : futures) {
            f.get();
        }
        long elapsedNanos = System.nanoTime() - startWall;
        pool.shutdown();

        long[] sorted = new long[latenciesNanos.size()];
        for (int i = 0; i < sorted.length; i++) {
            sorted[i] = latenciesNanos.get(i);
        }
        Arrays.sort(sorted);

        double elapsedSec = elapsedNanos / 1_000_000_000.0;
        double rps = okCount.get() / Math.max(0.0001, elapsedSec);

        System.out.printf(
                "BENCH mode=%s total=%d ok=%d err=%d concurrency=%d elapsed_ms=%.1f rps=%.2f min_ms=%.2f p50_ms=%.2f p95_ms=%.2f p99_ms=%.2f max_ms=%.2f%n",
                mode,
                total,
                okCount.get(),
                errCount.get(),
                concurrency,
                elapsedNanos / 1_000_000.0,
                rps,
                percentileMs(sorted, 0.0),
                percentileMs(sorted, 0.50),
                percentileMs(sorted, 0.95),
                percentileMs(sorted, 0.99),
                percentileMs(sorted, 1.0)
        );
    }

    private static double percentileMs(long[] sortedNanos, double p) {
        if (sortedNanos.length == 0) {
            return 0.0;
        }
        int idx = (int) Math.min(sortedNanos.length - 1, Math.max(0, Math.ceil(p * sortedNanos.length) - 1));
        return sortedNanos[idx] / 1_000_000.0;
    }
}
