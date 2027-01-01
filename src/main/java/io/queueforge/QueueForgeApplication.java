package io.queueforge;

import io.queueforge.config.StartupValidator;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationEnvironmentPreparedEvent;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.context.ApplicationListener;

import java.util.Arrays;
import java.util.Locale;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class QueueForgeApplication {

    public static void main(String[] args) {
        String cli = findArgValue(args, "--app.cli=");
        String role = findArgValue(args, "--app.role=");

        SpringApplicationBuilder builder = new SpringApplicationBuilder(QueueForgeApplication.class);
        builder.listeners((ApplicationListener<ApplicationEnvironmentPreparedEvent>) event ->
                StartupValidator.validateEnvironment(event.getEnvironment()));

        if (cli != null && !cli.isBlank()) {
            builder.web(WebApplicationType.NONE)
                    .properties(
                            "app.worker.enabled=false",
                            "spring.main.banner-mode=off",
                            "spring.main.log-startup-info=false",
                            "logging.level.root=OFF"
                    );
        } else if (role != null && "worker".equals(role.trim().toLowerCase(Locale.ROOT))) {
            builder.web(WebApplicationType.NONE);
        }

        try {
            var ctx = builder.run(args);
            if (cli != null && !cli.isBlank()) {
                int exitCode = org.springframework.boot.SpringApplication.exit(ctx);
                System.exit(exitCode);
            }
        } catch (RuntimeException ex) {
            Throwable root = ex;
            while (root.getCause() != null) {
                root = root.getCause();
            }
            String prefix = (cli != null && !cli.isBlank()) ? "CLI failed: " : "Startup failed: ";
            if (root instanceof IllegalStateException) {
                System.err.println(prefix + root.getMessage());
                System.exit(1);
            }
            if (cli != null && !cli.isBlank()) {
                System.err.println(prefix + root.getClass().getSimpleName()
                        + (root.getMessage() != null ? ": " + root.getMessage() : ""));
                System.exit(1);
            }
            throw ex;
        }
    }

    private static String findArgValue(String[] args, String prefix) {
        return Arrays.stream(args)
                .filter(arg -> arg != null && arg.startsWith(prefix))
                .map(arg -> arg.substring(prefix.length()))
                .findFirst()
                .orElse(null);
    }
}
