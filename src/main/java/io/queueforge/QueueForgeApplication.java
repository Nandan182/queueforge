package io.queueforge;

import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

import java.util.Arrays;
import java.util.Locale;

@SpringBootApplication(exclude = UserDetailsServiceAutoConfiguration.class)
@ConfigurationPropertiesScan
public class QueueForgeApplication {

    public static void main(String[] args) {
        String cli = findArgValue(args, "--app.cli=");
        String role = findArgValue(args, "--app.role=");

        SpringApplicationBuilder builder = new SpringApplicationBuilder(QueueForgeApplication.class);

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
            if (cli != null && !cli.isBlank()) {
                Throwable root = ex;
                while (root.getCause() != null) {
                    root = root.getCause();
                }
                System.err.println("CLI failed: " + root.getClass().getSimpleName()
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
