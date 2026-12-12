-- TaskForge Database Schema Migration V2
-- Adds a unique idempotency key for deduplicating job submissions

ALTER TABLE jobs ADD COLUMN idempotency_key VARCHAR(128);
CREATE UNIQUE INDEX idx_jobs_idempotency_key ON jobs(idempotency_key);
