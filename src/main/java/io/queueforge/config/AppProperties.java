package io.queueforge.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app")
public class AppProperties {

    private String role = "all";
    private String cli = "";
    private String keyName = "";
    private Security security = new Security();
    private Worker worker = new Worker();
    private Receiver receiver = new Receiver();

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getCli() {
        return cli;
    }

    public void setCli(String cli) {
        this.cli = cli;
    }

    public String getKeyName() {
        return keyName;
    }

    public void setKeyName(String keyName) {
        this.keyName = keyName;
    }

    public Security getSecurity() {
        return security;
    }

    public void setSecurity(Security security) {
        this.security = security;
    }

    public Worker getWorker() {
        return worker;
    }

    public void setWorker(Worker worker) {
        this.worker = worker;
    }

    public Receiver getReceiver() {
        return receiver;
    }

    public void setReceiver(Receiver receiver) {
        this.receiver = receiver;
    }

    public boolean isApiEnabled() {
        if (cli != null && !cli.isBlank()) {
            return false;
        }
        String r = normalizedRole();
        return "all".equals(r) || "api".equals(r);
    }

    public boolean isWorkerEnabled() {
        if (cli != null && !cli.isBlank()) {
            return false;
        }
        if (!worker.isEnabled()) {
            return false;
        }
        String r = normalizedRole();
        return "all".equals(r) || "worker".equals(r);
    }

    public boolean isReceiverRole() {
        return "receiver".equals(normalizedRole());
    }

    public String normalizedRole() {
        return role == null ? "all" : role.trim().toLowerCase(java.util.Locale.ROOT);
    }

    public static class Security {
        private String masterKey = "";
        private String adminPasswordHash = "";
        private boolean allowDevLoopbackHttp = false;

        public String getMasterKey() {
            return masterKey;
        }

        public void setMasterKey(String masterKey) {
            this.masterKey = masterKey;
        }

        public String getAdminPasswordHash() {
            return adminPasswordHash;
        }

        public void setAdminPasswordHash(String adminPasswordHash) {
            this.adminPasswordHash = adminPasswordHash;
        }

        public boolean isAllowDevLoopbackHttp() {
            return allowDevLoopbackHttp;
        }

        public void setAllowDevLoopbackHttp(boolean allowDevLoopbackHttp) {
            this.allowDevLoopbackHttp = allowDevLoopbackHttp;
        }
    }

    public static class Worker {
        private boolean enabled = true;
        private int concurrency = 8;
        private long leaseSeconds = 30;
        private long leaseMillis = 0;
        private long pollIntervalMs = 200;
        private int maxAttempts = 5;
        private long baseRetryDelayMs = 1000;
        private long maxRetryDelayMs = 60000;
        private int connectTimeoutMs = 3000;
        private int readTimeoutMs = 10000;
        private int maxResponseBytes = 65536;
        private Circuit circuit = new Circuit();

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getConcurrency() {
            return concurrency;
        }

        public void setConcurrency(int concurrency) {
            this.concurrency = concurrency;
        }

        public long getLeaseSeconds() {
            return leaseSeconds;
        }

        public void setLeaseSeconds(long leaseSeconds) {
            this.leaseSeconds = leaseSeconds;
        }

        public long getLeaseMillis() {
            return leaseMillis;
        }

        public void setLeaseMillis(long leaseMillis) {
            this.leaseMillis = leaseMillis;
        }

        public Duration effectiveLeaseDuration() {
            if (leaseMillis > 0) {
                return Duration.ofMillis(leaseMillis);
            }
            return Duration.ofSeconds(Math.max(1, leaseSeconds));
        }

        public long getPollIntervalMs() {
            return pollIntervalMs;
        }

        public void setPollIntervalMs(long pollIntervalMs) {
            this.pollIntervalMs = pollIntervalMs;
        }

        public int getMaxAttempts() {
            return maxAttempts;
        }

        public void setMaxAttempts(int maxAttempts) {
            this.maxAttempts = maxAttempts;
        }

        public long getBaseRetryDelayMs() {
            return baseRetryDelayMs;
        }

        public void setBaseRetryDelayMs(long baseRetryDelayMs) {
            this.baseRetryDelayMs = baseRetryDelayMs;
        }

        public long getMaxRetryDelayMs() {
            return maxRetryDelayMs;
        }

        public void setMaxRetryDelayMs(long maxRetryDelayMs) {
            this.maxRetryDelayMs = maxRetryDelayMs;
        }

        public int getConnectTimeoutMs() {
            return connectTimeoutMs;
        }

        public void setConnectTimeoutMs(int connectTimeoutMs) {
            this.connectTimeoutMs = connectTimeoutMs;
        }

        public int getReadTimeoutMs() {
            return readTimeoutMs;
        }

        public void setReadTimeoutMs(int readTimeoutMs) {
            this.readTimeoutMs = readTimeoutMs;
        }

        public int getMaxResponseBytes() {
            return maxResponseBytes;
        }

        public void setMaxResponseBytes(int maxResponseBytes) {
            this.maxResponseBytes = maxResponseBytes;
        }

        public Circuit getCircuit() {
            return circuit;
        }

        public void setCircuit(Circuit circuit) {
            this.circuit = circuit;
        }
    }

    public static class Circuit {
        private int failureThreshold = 5;
        private long baseCooldownMs = 15000;
        private long maxCooldownMs = 300000;

        public int getFailureThreshold() {
            return failureThreshold;
        }

        public void setFailureThreshold(int failureThreshold) {
            this.failureThreshold = failureThreshold;
        }

        public long getBaseCooldownMs() {
            return baseCooldownMs;
        }

        public void setBaseCooldownMs(long baseCooldownMs) {
            this.baseCooldownMs = baseCooldownMs;
        }

        public long getMaxCooldownMs() {
            return maxCooldownMs;
        }

        public void setMaxCooldownMs(long maxCooldownMs) {
            this.maxCooldownMs = maxCooldownMs;
        }
    }

    public static class Receiver {
        private String signingSecret = "";
        private long maxTimestampSkewSeconds = 300;

        public String getSigningSecret() {
            return signingSecret;
        }

        public void setSigningSecret(String signingSecret) {
            this.signingSecret = signingSecret;
        }

        public long getMaxTimestampSkewSeconds() {
            return maxTimestampSkewSeconds;
        }

        public void setMaxTimestampSkewSeconds(long maxTimestampSkewSeconds) {
            this.maxTimestampSkewSeconds = maxTimestampSkewSeconds;
        }
    }
}
