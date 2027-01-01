package io.queueforge;

import io.queueforge.config.AppProperties;
import io.queueforge.config.StartupValidator;
import io.queueforge.crypto.CryptoUtil;
import io.queueforge.crypto.SecretEncryptionService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StartupValidatorAndCryptoTest {

    @Test
    void secretEncryptionRoundTripsUsesRandomIvAndBindsToEndpointId() {
        String key = Base64.getEncoder().encodeToString(CryptoUtil.randomBytes(32));
        AppProperties props = new AppProperties();
        props.getSecurity().setMasterKey(key);
        SecretEncryptionService service = new SecretEncryptionService(props);

        UUID ep1 = UUID.randomUUID();
        UUID ep2 = UUID.randomUUID();
        String secret = "whsec_" + CryptoUtil.randomBase64Url(32);

        var e1 = service.encrypt(ep1, secret);
        var e2 = service.encrypt(ep1, secret);

        assertThat(e1.iv()).hasSize(12);
        assertThat(e1.iv()).isNotEqualTo(e2.iv());
        assertThat(service.decrypt(ep1, e1.ciphertext(), e1.iv())).isEqualTo(secret);

        // Wrong endpoint ID (AAD mismatch) must fail decryption
        assertThatThrownBy(() -> service.decrypt(ep2, e1.ciphertext(), e1.iv()))
                .isInstanceOf(IllegalStateException.class);

        // Tampered ciphertext must fail GCM authentication tag verification
        byte[] tampered = e1.ciphertext().clone();
        tampered[0] ^= 0x01;
        assertThatThrownBy(() -> service.decrypt(ep1, tampered, e1.iv()))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void startupValidatorFailsFastOutsideTestProfile() {
        String validKey = Base64.getEncoder().encodeToString(CryptoUtil.randomBytes(32));
        String validHash = new BCryptPasswordEncoder(4).encode("dummy-value");

        MockEnvironment env = new MockEnvironment()
                .withProperty("spring.datasource.url", "jdbc:postgresql://localhost:5432/queueforge")
                .withProperty("spring.datasource.username", "queueforge")
                .withProperty("spring.datasource.password", "dummy-db-pw");

        AppProperties props = new AppProperties();
        props.getSecurity().setMasterKey(validKey);
        props.getSecurity().setAdminPasswordHash(validHash);

        assertThatCode(() -> new StartupValidator(env, props).validate()).doesNotThrowAnyException();

        // Bad master key length
        props.getSecurity().setMasterKey(Base64.getEncoder().encodeToString(CryptoUtil.randomBytes(16)));
        assertThatThrownBy(() -> new StartupValidator(env, props).validate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("32 bytes");

        // Bad BCrypt hash
        props.getSecurity().setMasterKey(validKey);
        props.getSecurity().setAdminPasswordHash("not-a-bcrypt-hash");
        assertThatThrownBy(() -> new StartupValidator(env, props).validate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BCrypt");

        // Bad role
        props.getSecurity().setAdminPasswordHash(validHash);
        props.setRole("invalid");
        assertThatThrownBy(() -> new StartupValidator(env, props).validate())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.role");
    }
}
