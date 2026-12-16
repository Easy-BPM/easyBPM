ALTER TABLE process_execution_work ADD UNIQUE(process_instance_id,id,execution_token_id);
CREATE INDEX ix_process_occurrence_runtime ON process_instance(id) WHERE execution_model_version=2;
CREATE TABLE process_occurrence_notification (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    execution_token_id UUID NOT NULL,
    operation_id UUID NOT NULL,
    kind VARCHAR(32) NOT NULL CHECK (kind IN ('TASK_CREATED','TASK_COMPLETED','MESSAGE_EXPECTED')),
    payload JSONB NOT NULL CHECK (octet_length(payload::text)<=2097152),
    fingerprint VARCHAR(64) NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','LEASED','SENT','CANCELLED')),
    lease_id UUID,
    lease_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(operation_id,kind),
    FOREIGN KEY(process_instance_id,operation_id,execution_token_id) REFERENCES process_execution_work(process_instance_id,id,execution_token_id) ON DELETE CASCADE,
    CHECK ((state='LEASED')=(lease_id IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE INDEX ix_occurrence_notification_due ON process_occurrence_notification(created_at,id) WHERE state IN ('PENDING','LEASED');
CREATE TRIGGER occurrence_notification_model BEFORE INSERT OR UPDATE ON process_occurrence_notification FOR EACH ROW EXECUTE FUNCTION guard_model_two_work();
