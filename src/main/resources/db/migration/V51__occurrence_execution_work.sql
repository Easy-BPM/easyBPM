-- Dormant model-2 scheduling. No existing instance or admission policy is changed.
CREATE TABLE process_execution_work (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    execution_token_id UUID NOT NULL,
    kind VARCHAR(32) NOT NULL CHECK (kind IN ('EXECUTE','EXTERNAL','CHILD_RETURN')),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','RUNNING','SUCCEEDED','FAILED','UNKNOWN','CANCELLED')),
    attempt INTEGER NOT NULL DEFAULT 1 CHECK (attempt > 0),
    fence UUID,
    lease_until TIMESTAMPTZ,
    input_snapshot JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (octet_length(input_snapshot::text) <= 2097152),
    result JSONB CHECK (octet_length(result::text) <= 2097152),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(process_instance_id,id),
    UNIQUE(execution_token_id,kind),
    FOREIGN KEY(process_instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE,
    CHECK ((state='RUNNING') = (fence IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE INDEX ix_execution_work_pending ON process_execution_work(process_instance_id,created_at,id) WHERE state='PENDING';

CREATE TABLE process_execution_outbox (
    id UUID PRIMARY KEY,
    process_instance_id BIGINT NOT NULL REFERENCES process_instance(id) ON DELETE CASCADE,
    work_id UUID NOT NULL,
    attempt INTEGER NOT NULL CHECK (attempt > 0),
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING','LEASED','SENT','CANCELLED')),
    lease_id UUID,
    lease_until TIMESTAMPTZ,
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE(work_id,attempt),
    FOREIGN KEY(process_instance_id,work_id) REFERENCES process_execution_work(process_instance_id,id) ON DELETE CASCADE,
    CHECK ((state='LEASED') = (lease_id IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE INDEX ix_execution_outbox_due ON process_execution_outbox(available_at,id) WHERE state IN ('PENDING','LEASED');

CREATE TABLE process_join_reevaluation (
    process_instance_id BIGINT PRIMARY KEY REFERENCES process_instance(id) ON DELETE CASCADE,
    generation BIGINT NOT NULL DEFAULT 1 CHECK (generation > 0),
    completed_generation BIGINT NOT NULL DEFAULT 0 CHECK (completed_generation >= 0 AND completed_generation <= generation),
    cursor_node_id VARCHAR(255),
    available_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX ix_join_reevaluation_pending ON process_join_reevaluation(available_at,process_instance_id) WHERE generation > completed_generation;

CREATE FUNCTION guard_model_two_work() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM process_instance WHERE id=NEW.process_instance_id AND execution_model_version=2) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='EXECUTION_MODEL_UNSUPPORTED';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER execution_work_model BEFORE INSERT OR UPDATE ON process_execution_work FOR EACH ROW EXECUTE FUNCTION guard_model_two_work();
CREATE TRIGGER execution_outbox_model BEFORE INSERT OR UPDATE ON process_execution_outbox FOR EACH ROW EXECUTE FUNCTION guard_model_two_work();
CREATE TRIGGER join_reevaluation_model BEFORE INSERT OR UPDATE ON process_join_reevaluation FOR EACH ROW EXECUTE FUNCTION guard_model_two_work();
