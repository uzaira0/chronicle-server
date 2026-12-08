-- Validate after V13 releases its table lock. V13 already checks inserts and updates.
SET LOCAL lock_timeout = 0;
SET LOCAL statement_timeout = 0;

ALTER TABLE public.chronicle_usage_events VALIDATE CONSTRAINT chronicle_usage_events_capture_identity;
