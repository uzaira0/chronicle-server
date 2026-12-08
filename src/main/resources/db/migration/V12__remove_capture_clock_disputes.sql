-- chronicle:destructive-approved Remove obsolete dispute references. Preserve capture boundaries and audit history.
-- Use the migration session's timeout policy while the updater fences application writers.
SET LOCAL lock_timeout = 0;
SET LOCAL statement_timeout = 0;

-- The updater stops the old application before dropping this obsolete pointer to audit history.
-- squawk-ignore ban-drop-column
ALTER TABLE public.studies DROP COLUMN capture_clock_dispute_event_id;
-- The updater stops the old application before dropping this obsolete pointer to audit history.
-- squawk-ignore ban-drop-column
ALTER TABLE public.study_participants DROP COLUMN capture_clock_dispute_event_id;
