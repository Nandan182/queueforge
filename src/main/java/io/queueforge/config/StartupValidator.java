package io.queueforge.config;

import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Base64;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class StartupValidator {

    private static final Pattern BCRYPT_PATTERN =
            Pattern.compile("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$");
    private static final Set<String> VALID_ROLES = Set.of("all", "api", "worker", "receiver");

    private final Environment environment;
    private final AppProperties properties;

    public StartupValidator(Environment environment, AppProperties properties) {
        this.environment = environment;
        this.properties = properties;
    }

    @PostConstruct
    public void validate() {
        validateEnvironment(
                environment,
                properties.normalizedRole(),
                properties.getSecurity().getMasterKey(),
                properties.getSecurity().getAdminPasswordHash()
        );
    }

    public static void validateEnvironment(Environment environment) {
        String role = environment.getProperty("app.role", "all").trim().toLowerCase(Locale.ROOT);
        String masterKey = environment.getProperty("app.security.master-key", "");
        String adminHash = environment.getProperty("app.security.admin-password-hash", "");
        validateEnvironment(environment, role, masterKey, adminHash);
    }

    private static void validateEnvironment(
            Environment environment,
            String role,
            String masterKey,
            String adminHash
    ) {
        if (!VALID_ROLES.contains(role)) {
            throw new IllegalStateException("Invalid app.role: must be one of all, api, worker, receiver");
        }

        if (environment.acceptsProfiles(Profiles.of("test"))) {
            return;
        }

        String jdbcUrl = environment.getProperty("spring.datasource.url", "");
        requireNonBlank("DATABASE_URL", jdbcUrl);
        if (!jdbcUrl.startsWith("jdbc:postgresql://")) {
            throw new IllegalStateException("DATABASE_URL must start with jdbc:postgresql://");
        }
        requireNonBlank("DATABASE_USERNAME", environment.getProperty("spring.datasource.username"));
        requireNonBlank("DATABASE_PASSWORD", environment.getProperty("spring.datasource.password"));

        requireNonBlank("QUEUEFORGE_MASTER_KEY", masterKey);
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(masterKey.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("QUEUEFORGE_MASTER_KEY must be valid base64");
        }
        if (decoded.length != 32) {
            throw new IllegalStateException("QUEUEFORGE_MASTER_KEY must decode to exactly 32 bytes");
        }

        requireNonBlank("QUEUEFORGE_ADMIN_PASSWORD_HASH", adminHash);
        if (!BCRYPT_PATTERN.matcher(adminHash.trim()).matches()) {
            throw new IllegalStateException("QUEUEFORGE_ADMIN_PASSWORD_HASH must be a valid BCrypt hash");
        }
    }

    private static void requireNonBlank(String envName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing required environment variable: " + envName);
        }
    }
}
