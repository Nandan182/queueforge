package io.queueforge.security;

import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class RateLimitService {

    private static final long WINDOW_SECONDS = 60L;
    private static final int MAX_BUCKETS = 10_000;

    private final ConcurrentHashMap<String, WindowBucket> buckets = new ConcurrentHashMap<>();

    public RateLimitResult tryAcquire(String key, int maxPerMinute) {
        if (maxPerMinute <= 0) {
            return new RateLimitResult(true, 0L);
        }
        long nowEpoch = Instant.now().getEpochSecond();
        long windowStart = (nowEpoch / WINDOW_SECONDS) * WINDOW_SECONDS;

        if (buckets.size() >= MAX_BUCKETS) {
            evictExpired(windowStart);
            if (!buckets.containsKey(key) && buckets.size() >= MAX_BUCKETS) {
                long retryAfter = Math.max(1L, (windowStart + WINDOW_SECONDS) - nowEpoch);
                return new RateLimitResult(false, retryAfter);
            }
        }

        WindowBucket bucket = buckets.compute(key, (k, existing) -> {
            if (existing == null || existing.windowStartEpoch != windowStart) {
                return new WindowBucket(windowStart, new AtomicInteger(0));
            }
            return existing;
        });

        int count = bucket.counter.incrementAndGet();
        if (count > maxPerMinute) {
            long retryAfter = Math.max(1L, (windowStart + WINDOW_SECONDS) - nowEpoch);
            return new RateLimitResult(false, retryAfter);
        }
        return new RateLimitResult(true, 0L);
    }

    public void clearAll() {
        buckets.clear();
    }

    private void evictExpired(long currentWindowStart) {
        Iterator<Map.Entry<String, WindowBucket>> it = buckets.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, WindowBucket> entry = it.next();
            if (entry.getValue().windowStartEpoch < currentWindowStart) {
                it.remove();
            }
        }
    }

    public record RateLimitResult(boolean allowed, long retryAfterSeconds) {
    }

    private record WindowBucket(long windowStartEpoch, AtomicInteger counter) {
    }
}
