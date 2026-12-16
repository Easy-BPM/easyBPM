-- Retry creates a new wait identity; old timer/subscription IDs stay terminal.
DROP INDEX ux_subscription_occurrence;
CREATE UNIQUE INDEX ux_subscription_occurrence ON message_subscription(execution_token_id)
    WHERE execution_token_id IS NOT NULL AND status='AWAITING';
ALTER TABLE message_subscription ADD COLUMN execution_attempt INTEGER NOT NULL DEFAULT 1 CHECK (execution_attempt>0);
ALTER TABLE process_occurrence_notification ADD COLUMN execution_attempt INTEGER NOT NULL DEFAULT 1 CHECK (execution_attempt>0);
ALTER TABLE process_occurrence_notification DROP CONSTRAINT process_occurrence_notification_operation_id_kind_key;
ALTER TABLE process_occurrence_notification ADD UNIQUE(operation_id,execution_attempt,kind);
CREATE UNIQUE INDEX ux_occurrence_failure_attempt ON incident(process_instance_id,execution_token_id,external_reference_id)
    WHERE execution_token_id IS NOT NULL;
