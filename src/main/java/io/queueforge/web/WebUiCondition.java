package io.queueforge.web;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Locale;

public class WebUiCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        var env = context.getEnvironment();
        String cli = env.getProperty("app.cli", "");
        if (cli != null && !cli.isBlank()) {
            return false;
        }
        String role = env.getProperty("app.role", "all").trim().toLowerCase(Locale.ROOT);
        return "all".equals(role) || "api".equals(role);
    }
}
