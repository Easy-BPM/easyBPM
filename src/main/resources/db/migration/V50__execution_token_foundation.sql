ALTER TABLE process_instance ADD COLUMN execution_model_version INTEGER NOT NULL DEFAULT 1
    CHECK (execution_model_version IN (1, 2));

CREATE TABLE process_execution_token (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    node_id VARCHAR(255) NOT NULL,
    incoming_flow_id VARCHAR(255),
    birth_transition_id UUID NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE','WAITING','CONSUMED','CANCELLED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(process_instance_id, id)
);
CREATE INDEX idx_execution_token_marking ON process_execution_token(process_instance_id, status, node_id);
CREATE TABLE process_token_transition (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    request_fingerprint VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(process_instance_id, id)
);
CREATE TABLE process_token_transition_source (
    process_instance_id BIGINT NOT NULL,
    transition_id UUID NOT NULL,
    token_id UUID NOT NULL UNIQUE,
    PRIMARY KEY(transition_id, token_id),
    FOREIGN KEY(process_instance_id,transition_id) REFERENCES process_token_transition(process_instance_id,id) ON DELETE CASCADE,
    FOREIGN KEY(process_instance_id,token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE
);
ALTER TABLE process_execution_token ADD CONSTRAINT fk_token_birth_owner
    FOREIGN KEY(process_instance_id,birth_transition_id) REFERENCES process_token_transition(process_instance_id,id) ON DELETE CASCADE;
