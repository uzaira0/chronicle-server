-- Link a clock-disputed boundary to the existing transactional audit record until reviewed.
ALTER TABLE public.studies ADD COLUMN capture_clock_dispute_event_id uuid;
ALTER TABLE public.study_participants ADD COLUMN capture_clock_dispute_event_id uuid;
