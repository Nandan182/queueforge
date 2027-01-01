CREATE TABLE api_keys (
    id         UUID PRIMARY KEY,
    name       TEXT NOT NULL,
    key_prefix TEXT NOT NULL,
    key_hash   TEXT NOT NULL UNIQUE,
    active     BOOLEAN NOT NULL DEFAULT true,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE endpoints (
    id                         UUID PRIMARY KEY,
    api_key_id                 UUID NOT NULL REFERENCES api_keys(id),
    url                        TEXT NOT NULL,
    description                TEXT,
    event_types                TEXT[] NOT NULL DEFAULT '{}',
    encrypted_secret           BYTEA NOT NULL,
    secret_iv                  BYTEA NOT NULL,
    active                     BOOLEAN NOT NULL DEFAULT true,
    deactivated_at             TIMESTAMPTZ,
    circuit_state              TEXT NOT NULL DEFAULT 'CLOSED'
                               CHECK (circuit_state IN ('CLOSED', 'OPEN', 'HALF_OPEN')),
    consecutive_failures       INT NOT NULL DEFAULT 0,
    circuit_open_count         INT NOT NULL DEFAULT 0,
    circuit_open_until         TIMESTAMPTZ,
    half_open_probe_token      UUID,
    half_open_probe_expires_at TIMESTAMPTZ,
    circuit_deferrals          BIGINT NOT NULL DEFAULT 0,
    created_at                 TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at                 TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_endpoints_api_key_active ON endpoints (api_key_id, active);

CREATE TABLE idempotency_keys (
    api_key_id      UUID NOT NULL REFERENCES api_keys(id),
    idempotency_key TEXT NOT NULL,
    request_hash    TEXT NOT NULL,
    response_status INT NOT NULL,
    response_body   TEXT NOT NULL,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (api_key_id, idempotency_key)
);

CREATE TABLE events (
    id          UUID PRIMARY KEY,
    api_key_id  UUID NOT NULL REFERENCES api_keys(id),
    event_type  TEXT NOT NULL,
    payload     JSONB NOT NULL,
    raw_payload TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_events_api_key_created_at ON events (api_key_id, created_at DESC);

CREATE TABLE deliveries (
    id               UUID PRIMARY KEY,
    api_key_id       UUID NOT NULL REFERENCES api_keys(id),
    event_id         UUID NOT NULL REFERENCES events(id),
    endpoint_id      UUID NOT NULL REFERENCES endpoints(id),
    status           TEXT NOT NULL
                     CHECK (status IN ('PENDING', 'IN_FLIGHT', 'DELIVERED', 'DEAD_LETTER')),
    attempt_count    INT NOT NULL DEFAULT 0,
    max_attempts     INT NOT NULL DEFAULT 5,
    next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_token      UUID,
    lease_expires_at TIMESTAMPTZ,
    worker_id        TEXT,
    last_error       TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_deliveries_status_next_attempt ON deliveries (status, next_attempt_at);
CREATE INDEX idx_deliveries_status_lease_expires ON deliveries (status, lease_expires_at);
CREATE INDEX idx_deliveries_api_key_status ON deliveries (api_key_id, status);
CREATE INDEX idx_deliveries_endpoint_status ON deliveries (endpoint_id, status);

CREATE TABLE delivery_attempts (
    id               UUID PRIMARY KEY,
    delivery_id      UUID NOT NULL REFERENCES deliveries(id),
    attempt_number   INT NOT NULL,
    lease_token      UUID NOT NULL,
    http_status      INT,
    response_snippet TEXT,
    error_message    TEXT,
    latency_ms       INT,
    attempted_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_delivery_attempts_delivery_attempted ON delivery_attempts (delivery_id, attempted_at);
