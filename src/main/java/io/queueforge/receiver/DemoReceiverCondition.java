package io.queueforge.receiver;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Profiles;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Locale;

public class DemoReceiverCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        var env = context.getEnvironment();
        String cli = env.getProperty("app.cli", "");
        if (cli != null && !cli.isBlank()) {
            return false;
        }
        String role = env.getProperty("app.role", "all").trim().toLowerCase(Locale.ROOT);
        if ("worker".equals(role)) {
            return false;
        }
        if ("receiver".equals(role)) {
            return true;
        }
        return env.acceptsProfiles(Profiles.of("dev")) && !env.acceptsProfiles(Profiles.of("prod"));
    }
}
