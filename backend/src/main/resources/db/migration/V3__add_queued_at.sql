-- TaskForge Database Schema Migration V3
-- Tracks active queue entry time separately from creation time so delayed jobs do not inflate queue wait metrics

ALTER TABLE jobs ADD COLUMN queued_at TIMESTAMP WITH TIME ZONE;
