package io.queueforge.cli;

import io.queueforge.config.AppProperties;
import io.queueforge.service.ApiKeyService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnExpression("!'${app.cli:}'.trim().isEmpty()")
public class ApiKeyCliRunner implements ApplicationRunner, ExitCodeGenerator {

    private final AppProperties properties;
    private final ApiKeyService apiKeyService;
    private int exitCode = 0;

    public ApiKeyCliRunner(AppProperties properties, ApiKeyService apiKeyService) {
        this.properties = properties;
        this.apiKeyService = apiKeyService;
    }

    @Override
    public void run(ApplicationArguments args) {
        String command = properties.getCli() == null ? "" : properties.getCli().trim();
        if (!"create-api-key".equals(command)) {
            System.err.println("Unknown CLI command: " + command);
            exitCode = 1;
            return;
        }
        String keyName = properties.getKeyName() == null ? "" : properties.getKeyName().trim();
        if (keyName.isEmpty() || keyName.length() > 128) {
            System.err.println("Usage: --app.cli=create-api-key --app.key-name=<name (1-128 chars)>");
            exitCode = 1;
            return;
        }
        var created = apiKeyService.createApiKey(keyName);
        System.out.println(created.rawKey());
        exitCode = 0;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
