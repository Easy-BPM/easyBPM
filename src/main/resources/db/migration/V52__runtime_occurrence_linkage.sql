-- Null links preserve legacy instances. Model-2 records must identify their occurrence.
ALTER TABLE task ADD COLUMN execution_token_id UUID;
ALTER TABLE message_subscription ADD COLUMN execution_token_id UUID;
ALTER TABLE worker_request ADD COLUMN execution_token_id UUID;
ALTER TABLE extension_invocation ADD COLUMN execution_token_id UUID;
ALTER TABLE decision_task_pin ADD COLUMN execution_token_id UUID;
ALTER TABLE call_activity_mapping ADD COLUMN parent_execution_token_id UUID;
ALTER TABLE incident ADD COLUMN execution_token_id UUID;

ALTER TABLE task ADD FOREIGN KEY(process_instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;
ALTER TABLE message_subscription ADD FOREIGN KEY(process_instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;
ALTER TABLE worker_request ADD FOREIGN KEY(process_instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;
ALTER TABLE extension_invocation ADD FOREIGN KEY(process_instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;
ALTER TABLE decision_task_pin ADD FOREIGN KEY(instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;
ALTER TABLE call_activity_mapping ADD FOREIGN KEY(parent_instance_id,parent_execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;
ALTER TABLE incident ADD FOREIGN KEY(process_instance_id,execution_token_id) REFERENCES process_execution_token(process_instance_id,id) ON DELETE CASCADE;

ALTER TABLE message_subscription DROP CONSTRAINT message_subscription_process_instance_id_node_id_key;
CREATE UNIQUE INDEX ux_subscription_legacy_node ON message_subscription(process_instance_id,node_id) WHERE execution_token_id IS NULL;
CREATE UNIQUE INDEX ux_subscription_occurrence ON message_subscription(execution_token_id) WHERE execution_token_id IS NOT NULL;
DROP INDEX ux_extension_active_entry;
CREATE UNIQUE INDEX ux_extension_active_entry ON extension_invocation(process_instance_id,node_id) WHERE active AND execution_token_id IS NULL;
CREATE UNIQUE INDEX ux_extension_active_occurrence ON extension_invocation(execution_token_id) WHERE active AND execution_token_id IS NOT NULL;
ALTER TABLE decision_task_pin DROP CONSTRAINT decision_task_pin_instance_node;
CREATE UNIQUE INDEX ux_decision_pin_legacy_node ON decision_task_pin(instance_id,node_id) WHERE execution_token_id IS NULL;
CREATE UNIQUE INDEX ux_decision_pin_occurrence ON decision_task_pin(execution_token_id) WHERE execution_token_id IS NOT NULL;
CREATE UNIQUE INDEX ux_task_occurrence ON task(execution_token_id) WHERE execution_token_id IS NOT NULL;
CREATE UNIQUE INDEX ux_call_occurrence ON call_activity_mapping(parent_execution_token_id) WHERE parent_execution_token_id IS NOT NULL;
CREATE INDEX ix_worker_occurrence ON worker_request(execution_token_id) WHERE execution_token_id IS NOT NULL;
CREATE INDEX ix_incident_occurrence ON incident(execution_token_id) WHERE execution_token_id IS NOT NULL;

CREATE FUNCTION guard_runtime_occurrence() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE owner_id BIGINT; token_id UUID; model INTEGER;
BEGIN
    owner_id := (to_jsonb(NEW)->>TG_ARGV[0])::bigint;
    token_id := (to_jsonb(NEW)->>TG_ARGV[1])::uuid;
    SELECT execution_model_version INTO model FROM process_instance WHERE id=owner_id;
    IF (model=1 AND token_id IS NOT NULL) OR (model=2 AND token_id IS NULL) THEN
        RAISE EXCEPTION USING ERRCODE='23514', MESSAGE='EXECUTION_OCCURRENCE_REQUIRED';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER task_occurrence_owner BEFORE INSERT OR UPDATE ON task FOR EACH ROW EXECUTE FUNCTION guard_runtime_occurrence('process_instance_id','execution_token_id');
CREATE TRIGGER subscription_occurrence_owner BEFORE INSERT OR UPDATE ON message_subscription FOR EACH ROW EXECUTE FUNCTION guard_runtime_occurrence('process_instance_id','execution_token_id');
CREATE TRIGGER worker_occurrence_owner BEFORE INSERT OR UPDATE ON worker_request FOR EACH ROW EXECUTE FUNCTION guard_runtime_occurrence('process_instance_id','execution_token_id');
CREATE TRIGGER extension_occurrence_owner BEFORE INSERT OR UPDATE ON extension_invocation FOR EACH ROW EXECUTE FUNCTION guard_runtime_occurrence('process_instance_id','execution_token_id');
CREATE TRIGGER decision_occurrence_owner BEFORE INSERT OR UPDATE ON decision_task_pin FOR EACH ROW EXECUTE FUNCTION guard_runtime_occurrence('instance_id','execution_token_id');
CREATE TRIGGER call_occurrence_owner BEFORE INSERT OR UPDATE ON call_activity_mapping FOR EACH ROW EXECUTE FUNCTION guard_runtime_occurrence('parent_instance_id','parent_execution_token_id');
-- Process-level incidents intentionally do not require an occurrence; their optional FK still enforces ownership.
