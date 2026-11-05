-- Apply before starting the new backend. Stop old workers before enabling recovery.
-- Additive/idempotent migration: existing terminal results and statuses are unchanged.
BEGIN;
ALTER TABLE chat_jobs ADD COLUMN IF NOT EXISTS attempt_id uuid;
ALTER TABLE chat_jobs ADD COLUMN IF NOT EXISTS lease_expires_at timestamp without time zone;
ALTER TABLE chat_jobs ADD COLUMN IF NOT EXISTS attempt_count integer NOT NULL DEFAULT 0;
CREATE INDEX IF NOT EXISTS idx_chat_jobs_recovery ON chat_jobs (status, lease_expires_at, id);
COMMIT;
-- Legacy PROCESSING rows with NULL lease are recovered only by the new recovery API.
-- Do not run the new worker alongside old workers (old callbacks carry no attempt ID).
