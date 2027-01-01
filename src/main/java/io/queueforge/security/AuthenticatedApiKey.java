package io.queueforge.security;

import java.util.UUID;

public record AuthenticatedApiKey(UUID id, String name, String keyPrefix) {
}
