package io.queueforge.worker;

import io.queueforge.config.AppProperties;
import io.queueforge.crypto.SecretEncryptionService;
import io.queueforge.crypto.WebhookSigner;
import io.queueforge.worker.WorkerJobRepository.ClaimedJob;
import io.queueforge.worker.WorkerJobRepository.FinalizeStatus;
import io.queueforge.worker.WorkerJobRepository.PrepareResult;
import io.queueforge.worker.WorkerJobRepository.PreparedJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@ConditionalOnExpression("${app.worker.enabled:true} && ('${app.role:all}' == 'all' || '${app.role:all}' == 'worker') && '${app.cli:}'.trim().isEmpty()")
public class WorkerEngine implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(WorkerEngine.class);

    private final WorkerJobRepository repository;
    private final SecretEncryptionService encryptionService;
    private final WebhookHttpClient httpClient;
    private final AppProperties.Worker workerProps;
    private final String workerId;
    private final int concurrency;
    private final long leaseMs;
    private final Semaphore slots;
    private final ConcurrentHashMap<UUID, ActiveClaim> activeClaims = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private ExecutorService workerPool;
    private ScheduledExecutorService poller;
    private ScheduledExecutorService heartbeatScheduler;

    public WorkerEngine(
            WorkerJobRepository repository,
            SecretEncryptionService encryptionService,
            WebhookHttpClient httpClient,
            AppProperties properties
    ) {
        this.repository = repository;
        this.encryptionService = encryptionService;
        this.httpClient = httpClient;
        this.workerProps = properties.getWorker();
        this.concurrency = Math.max(1, workerProps.getConcurrency());
        this.leaseMs = Math.max(100L, workerProps.effectiveLeaseDuration().toMillis());
        this.slots = new Semaphore(this.concurrency);
        this.workerId = "worker-" + ManagementFactory.getRuntimeMXBean().getName() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Override
    public void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        AtomicInteger threadIdx = new AtomicInteger(1);
        this.workerPool = Executors.newFixedThreadPool(concurrency, r -> {
            Thread t = new Thread(r, "qf-worker-" + threadIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
        this.poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "qf-poller");
            // Keep standalone headless worker JVMs (--app.role=worker) alive until SIGTERM/SIGKILL.
            t.setDaemon(false);
            return t;
        });
        this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "qf-heartbeat");
            t.setDaemon(true);
            return t;
        });

        long heartbeatIntervalMs = Math.max(50L, leaseMs / 3L);
        long pollIntervalMs = Math.max(25L, workerProps.getPollIntervalMs());

        heartbeatScheduler.scheduleWithFixedDelay(this::runHeartbeats, heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS);
        poller.scheduleWithFixedDelay(this::pollOnceSafe, 0L, pollIntervalMs, TimeUnit.MILLISECONDS);
        log.info("Worker engine started: id={} concurrency={} leaseMs={} heartbeatMs={}",
                workerId, concurrency, leaseMs, heartbeatIntervalMs);
    }

    @Override
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        shutdownExecutor(poller, 5);
        shutdownExecutor(heartbeatScheduler, 5);
        shutdownExecutor(workerPool, 15);
        log.info("Worker engine stopped: id={}", workerId);
    }

    @Override
    public boolean isRunning() {
        return running.get();
    }

    public int getActiveClaimCount() {
        return activeClaims.size();
    }

    public String getWorkerId() {
        return workerId;
    }

    private void pollOnceSafe() {
        if (!running.get()) {
            return;
        }
        try {
            pollOnce();
        } catch (Exception e) {
            log.warn("Worker poll error: {}", e.getClass().getSimpleName());
        }
    }

    void pollOnce() {
        int acquired = 0;
        while (acquired < concurrency && slots.tryAcquire()) {
            acquired++;
        }
        if (acquired <= 0) {
            return;
        }

        List<ClaimedJob> claimed;
        try {
            // Phase 1: claim transaction (touches deliveries only).
            claimed = repository.claimBatch(acquired, workerId, leaseMs);
        } catch (Exception e) {
            slots.release(acquired);
            throw e;
        }

        int unused = acquired - claimed.size();
        if (unused > 0) {
            slots.release(unused);
        }

        for (ClaimedJob job : claimed) {
            ActiveClaim claim = new ActiveClaim(job.deliveryId(), job.leaseToken(), job.endpointId(), new AtomicBoolean(false));
            activeClaims.put(job.deliveryId(), claim);
            try {
                workerPool.submit(() -> executeClaimedJob(job, claim));
            } catch (RuntimeException e) {
                activeClaims.remove(job.deliveryId(), claim);
                slots.release();
                log.warn("Failed to dispatch claimed job: {}", e.getClass().getSimpleName());
            }
        }
    }

    private void executeClaimedJob(ClaimedJob claimed, ActiveClaim activeClaim) {
        try {
            // Phase 2: prepare transaction (endpoint + delivery locked, attempt counted before HTTP).
            PrepareResult prep = repository.prepareJob(claimed, leaseMs);
            if (!prep.shouldSend()) {
                return;
            }
            PreparedJob job = prep.job();
            if (job.isHalfOpenProbe()) {
                activeClaim.isHalfOpenProbe().set(true);
            }

            // Phase 3: outbound signed HTTP POST outside any DB transaction.
            String secret = encryptionService.decrypt(job.endpointId(), job.encryptedSecret(), job.secretIv());
            long timestampSeconds = Instant.now().getEpochSecond();
            String signature = WebhookSigner.sign(job.eventId().toString(), timestampSeconds, job.rawPayload(), secret);

            WebhookHttpClient.DeliveryHttpResult httpResult = httpClient.sendWebhook(
                    job.url(),
                    job.eventId().toString(),
                    timestampSeconds,
                    job.rawPayload(),
                    signature
            );

            // Phase 4: finalize transaction (guarded by fencing lease_token).
            FinalizeStatus status = repository.finalizeJob(job, httpResult);
            if (status == FinalizeStatus.STALE) {
                log.debug("Discarded stale finalize result for delivery {}", job.deliveryId());
            }
        } catch (Exception e) {
            log.warn("Worker job execution error for delivery {}: {}", claimed.deliveryId(), e.getClass().getSimpleName());
        } finally {
            activeClaims.remove(claimed.deliveryId(), activeClaim);
            slots.release();
        }
    }

    private void runHeartbeats() {
        for (ActiveClaim claim : activeClaims.values()) {
            try {
                int updated = repository.renewDeliveryLease(claim.deliveryId(), claim.leaseToken(), leaseMs);
                if (updated == 0) {
                    activeClaims.remove(claim.deliveryId(), claim);
                    continue;
                }
                if (claim.isHalfOpenProbe().get()) {
                    repository.renewHalfOpenProbe(claim.endpointId(), claim.leaseToken(), leaseMs);
                }
            } catch (Exception e) {
                log.warn("Heartbeat failed for delivery {}: {}", claim.deliveryId(), e.getClass().getSimpleName());
            }
        }
    }

    private void shutdownExecutor(ExecutorService executor, long timeoutSeconds) {
        if (executor == null) {
            return;
        }
        executor.shutdown();
        try {
            if (!executor.awaitTermination(timeoutSeconds, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private record ActiveClaim(UUID deliveryId, UUID leaseToken, UUID endpointId, AtomicBoolean isHalfOpenProbe) {
    }
}
