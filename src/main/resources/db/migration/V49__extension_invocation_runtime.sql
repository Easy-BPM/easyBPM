CREATE TABLE extension_invocation (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    node_id VARCHAR(255) NOT NULL,
    extension_id VARCHAR(128) NOT NULL,
    extension_version VARCHAR(32) NOT NULL,
    action_id VARCHAR(64) NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    snapshot JSONB NOT NULL,
    attempt INTEGER NOT NULL CHECK (attempt > 0),
    state VARCHAR(32) NOT NULL,
    fence UUID,
    deadline TIMESTAMPTZ,
    result JSONB,
    failure_code VARCHAR(64),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    applied BOOLEAN NOT NULL DEFAULT FALSE,
    queued_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (state IN ('PENDING','RUNNING','SUCCEEDED','FAILED','OUTCOME_UNKNOWN','CANCELLED')),
    CHECK (octet_length(snapshot::text) <= 2097152)
);
CREATE TABLE extension_definition_binding (
    process_definition_id BIGINT NOT NULL REFERENCES process_definition(id) ON DELETE CASCADE,
    node_id VARCHAR(255) NOT NULL,
    descriptor JSONB NOT NULL,
    fingerprint VARCHAR(64) NOT NULL,
    PRIMARY KEY(process_definition_id,node_id)
);
CREATE UNIQUE INDEX ux_extension_active_entry ON extension_invocation(process_instance_id,node_id) WHERE active;
CREATE INDEX ix_extension_recovery ON extension_invocation(state,updated_at) WHERE active;
CREATE TABLE extension_invocation_attempt (
    invocation_id UUID NOT NULL REFERENCES extension_invocation(id) ON DELETE CASCADE,
    attempt INTEGER NOT NULL,
    state VARCHAR(32) NOT NULL,
    reason VARCHAR(64),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(invocation_id,attempt)
);
