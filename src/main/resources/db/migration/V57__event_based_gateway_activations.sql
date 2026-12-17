CREATE TABLE process_event_gateway_activation (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    gateway_node_id VARCHAR(255) NOT NULL,
    source_token_id UUID NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'WAITING' CHECK (state IN ('WAITING','WON','CANCELLED')),
    winner_token_id UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    completed_at TIMESTAMPTZ,
    UNIQUE(process_instance_id,id),
    FOREIGN KEY(process_instance_id,source_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE,
    CHECK ((state='WAITING' AND winner_token_id IS NULL AND completed_at IS NULL)
        OR (state='WON' AND winner_token_id IS NOT NULL AND completed_at IS NOT NULL)
        OR (state='CANCELLED' AND completed_at IS NOT NULL))
);

ALTER TABLE process_execution_token ADD COLUMN event_gateway_activation_id UUID;
ALTER TABLE process_execution_token ADD CONSTRAINT fk_event_gateway_token_activation
    FOREIGN KEY(process_instance_id,event_gateway_activation_id)
    REFERENCES process_event_gateway_activation(process_instance_id,id) ON DELETE CASCADE;

CREATE INDEX ix_event_gateway_activation_waiting
    ON process_event_gateway_activation(process_instance_id,created_at,id) WHERE state='WAITING';
CREATE INDEX ix_execution_token_event_gateway_activation
    ON process_execution_token(process_instance_id,event_gateway_activation_id,status)
    WHERE event_gateway_activation_id IS NOT NULL;
