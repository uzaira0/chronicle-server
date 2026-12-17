-- Only the control-plane columns used by the new storage tables. Rhizome normally creates these.
CREATE ROLE chronicle_app NOLOGIN;
CREATE ROLE chronicle_maintenance NOLOGIN;
CREATE TABLE public.studies (study_id uuid PRIMARY KEY, settings jsonb NOT NULL);
CREATE TABLE public.study_participants (
    study_id uuid, participant_id text, participation_status text NOT NULL DEFAULT 'ENROLLED',
    processing_blocked_at timestamptz, PRIMARY KEY (study_id, participant_id)
);
CREATE TABLE public.devices (
    device_type text,
    study_id uuid, random_device_id uuid, participant_id text NOT NULL,
    PRIMARY KEY (study_id, random_device_id),
    FOREIGN KEY (study_id, participant_id) REFERENCES public.study_participants
);
ALTER TABLE public.studies ENABLE ROW LEVEL SECURITY;
CREATE POLICY allowed ON public.studies USING (
    study_id = ANY (string_to_array(current_setting('app.authorized_studies', true), ',')::uuid[])
);
ALTER TABLE public.devices ENABLE ROW LEVEL SECURITY;
CREATE POLICY allowed ON public.devices USING (study_id IN (SELECT study_id FROM public.studies));
ALTER TABLE public.study_participants ENABLE ROW LEVEL SECURITY;
CREATE POLICY allowed ON public.study_participants USING (study_id IN (SELECT study_id FROM public.studies));
GRANT SELECT ON public.studies, public.devices, public.study_participants TO chronicle_app;
SELECT version(), current_setting('wal_compression'), extversion FROM pg_extension WHERE extname = 'pg_tde';
