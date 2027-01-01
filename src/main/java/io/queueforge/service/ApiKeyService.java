package io.queueforge.service;

import io.queueforge.crypto.CryptoUtil;
import io.queueforge.security.AuthenticatedApiKey;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.UUID;

@Service
public class ApiKeyService {

    private static final String KEY_PREFIX = "qf_live_";

    private final JdbcClient jdbcClient;

    public ApiKeyService(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public CreatedApiKey createApiKey(String name) {
        UUID id = UUID.randomUUID();
        String rawKey = KEY_PREFIX + CryptoUtil.randomBase64Url(32);
        String displayPrefix = rawKey.substring(0, Math.min(16, rawKey.length()));
        String keyHash = CryptoUtil.sha256Hex(rawKey);

        jdbcClient.sql("""
                INSERT INTO api_keys (id, name, key_prefix, key_hash, active, created_at)
                VALUES (:id, :name, :keyPrefix, :keyHash, true, now())
                """)
                .param("id", id)
                .param("name", name)
                .param("keyPrefix", displayPrefix)
                .param("keyHash", keyHash)
                .update();

        return new CreatedApiKey(id, name, displayPrefix, rawKey);
    }

    public Optional<AuthenticatedApiKey> authenticate(String rawKey) {
        if (rawKey == null || rawKey.isBlank()) {
            return Optional.empty();
        }
        String candidateHash = CryptoUtil.sha256Hex(rawKey);
        return jdbcClient.sql("""
                SELECT id, name, key_prefix, key_hash, active
                FROM api_keys
                WHERE key_hash = :keyHash
                """)
                .param("keyHash", candidateHash)
                .query((rs, rowNum) -> new StoredApiKey(
                        rs.getObject("id", UUID.class),
                        rs.getString("name"),
                        rs.getString("key_prefix"),
                        rs.getString("key_hash"),
                        rs.getBoolean("active")
                ))
                .optional()
                .filter(StoredApiKey::active)
                .filter(stored -> CryptoUtil.constantTimeEquals(candidateHash, stored.keyHash()))
                .map(stored -> new AuthenticatedApiKey(stored.id(), stored.name(), stored.keyPrefix()));
    }

    public record CreatedApiKey(UUID id, String name, String keyPrefix, String rawKey) {
    }

    private record StoredApiKey(UUID id, String name, String keyPrefix, String keyHash, boolean active) {
    }
}
