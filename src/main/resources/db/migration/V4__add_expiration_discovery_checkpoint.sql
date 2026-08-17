ALTER TABLE expiration_job_checkpoint
    ADD COLUMN next_claim_source VARCHAR(8)
        CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT chk_expiration_next_claim_source CHECK (
        next_claim_source IS NULL OR next_claim_source IN ('RETRY', 'FRESH')
    );

UPDATE expiration_job_checkpoint
   SET next_claim_source = 'RETRY',
       updated_at = UTC_TIMESTAMP(6)
 WHERE job_name = 'pending-expiration';

ALTER TABLE expiration_work_claim
    ADD COLUMN ready_at DATETIME(6)
        GENERATED ALWAYS AS (GREATEST(next_attempt_at, lease_until)) VIRTUAL
        AFTER next_attempt_at,
    ADD INDEX idx_expiration_claim_ready (ready_at, enrollment_id);

INSERT INTO expiration_job_checkpoint (
    job_name,
    cursor_hold_expires_at,
    cursor_enrollment_id,
    next_claim_source,
    updated_at
) VALUES (
    'pending-expiration-discovery',
    NULL,
    NULL,
    NULL,
    UTC_TIMESTAMP(6)
);
