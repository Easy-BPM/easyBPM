ALTER TABLE process_occurrence_notification DROP CONSTRAINT process_occurrence_notification_kind_check;
ALTER TABLE process_occurrence_notification ADD CONSTRAINT process_occurrence_notification_kind_check
    CHECK (kind IN ('TASK_CREATED','TASK_COMPLETED','MESSAGE_EXPECTED','MESSAGE_THROWN'));
