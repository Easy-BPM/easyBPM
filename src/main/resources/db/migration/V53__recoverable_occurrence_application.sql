ALTER TABLE process_execution_work ADD COLUMN entered_at TIMESTAMPTZ;
-- A marking change invalidates the scan proof, but does not reset its fairness cursor.
ALTER TABLE process_join_reevaluation ADD COLUMN scan_generation BIGINT;
ALTER TABLE process_join_reevaluation ADD COLUMN scan_remaining JSONB;
ALTER TABLE process_join_reevaluation ADD CHECK (
    (scan_generation IS NULL AND scan_remaining IS NULL) OR
    (scan_generation IS NOT NULL AND scan_generation<=generation AND jsonb_typeof(scan_remaining)='array')
);
CREATE INDEX ix_execution_work_unapplied ON process_execution_work(process_instance_id,id) WHERE state='PENDING' AND entered_at IS NULL;
