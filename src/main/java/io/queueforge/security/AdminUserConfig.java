package io.queueforge.security;

import io.queueforge.config.AppProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class AdminUserConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    public UserDetailsService adminUserDetailsService(AppProperties properties) {
        String hash = properties.getSecurity().getAdminPasswordHash();
        if (hash == null || hash.isBlank()) {
            throw new IllegalStateException("QUEUEFORGE_ADMIN_PASSWORD_HASH is not configured");
        }
        String trimmedHash = hash.trim();
        return username -> {
            if ("admin".equals(username)) {
                // Return a fresh UserDetails instance because ProviderManager calls eraseCredentials() after auth.
                return User.withUsername("admin")
                        .password(trimmedHash)
                        .roles("ADMIN")
                        .build();
            }
            throw new UsernameNotFoundException("Invalid credentials");
        };
    }
}
