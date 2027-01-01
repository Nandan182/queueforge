package io.queueforge.crypto;

import io.queueforge.config.AppProperties;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.UUID;

@Service
public class SecretEncryptionService {

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKey masterKey;

    public SecretEncryptionService(AppProperties properties) {
        String encoded = properties.getSecurity().getMasterKey();
        if (encoded == null || encoded.isBlank()) {
            throw new IllegalStateException("QUEUEFORGE_MASTER_KEY is not configured");
        }
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("QUEUEFORGE_MASTER_KEY must be valid base64");
        }
        if (keyBytes.length != 32) {
            throw new IllegalStateException("QUEUEFORGE_MASTER_KEY must decode to exactly 32 bytes");
        }
        this.masterKey = new SecretKeySpec(keyBytes, "AES");
    }

    public EncryptedSecret encrypt(UUID endpointId, String plaintext) {
        try {
            byte[] iv = CryptoUtil.randomBytes(IV_BYTES);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, masterKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(endpointId.toString().getBytes(StandardCharsets.UTF_8));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return new EncryptedSecret(ciphertext, iv);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to encrypt endpoint secret", e);
        }
    }

    public String decrypt(UUID endpointId, byte[] ciphertext, byte[] iv) {
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, masterKey, new GCMParameterSpec(TAG_BITS, iv));
            cipher.updateAAD(endpointId.toString().getBytes(StandardCharsets.UTF_8));
            byte[] plaintext = cipher.doFinal(ciphertext);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to decrypt endpoint secret", e);
        }
    }

    public record EncryptedSecret(byte[] ciphertext, byte[] iv) {
    }
}
