-- Historical IDs are read under the same study policies as the records they identify.
-- No access to evidence hashes or to the archive itself is required.
DO $$
DECLARE
    relation text;
BEGIN
    FOREACH relation IN ARRAY ARRAY['v17_record_identity', 'v17_diagnostic_identity',
                                    'v17_usage_identity', 'v17_screen_time_identity'] LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', relation);
        EXECUTE format('DROP POLICY IF EXISTS export_ids ON public.%I', relation);
        EXECUTE format('CREATE POLICY export_ids ON public.%I FOR SELECT TO chronicle_app
                        USING (stream_id IN (SELECT stream_id FROM public.streams))', relation);
    END LOOP;
END $$;
GRANT SELECT (stream_id, record_id, original_id, producer_version) ON public.v17_record_identity TO chronicle_app;
GRANT SELECT (stream_id, record_id, event_id) ON public.v17_diagnostic_identity TO chronicle_app;
GRANT SELECT (stream_id, record_id, client_event_id) ON public.v17_usage_identity TO chronicle_app;
GRANT SELECT (stream_id, record_id, client_record_id, had_first_pickup, had_longest_activity, had_screen_time_update)
    ON public.v17_screen_time_identity TO chronicle_app;

CREATE OR REPLACE VIEW public.export_historical_ids WITH (security_invoker = true) AS
SELECT stream_id, record_id, original_id AS client_id, producer_version,
       false AS had_first_pickup, false AS had_longest_activity, false AS had_screen_time_update
FROM public.v17_record_identity
UNION ALL SELECT stream_id, record_id, event_id, NULL, false, false, false FROM public.v17_diagnostic_identity
UNION ALL SELECT stream_id, record_id, client_event_id, NULL, false, false, false FROM public.v17_usage_identity
UNION ALL SELECT stream_id, record_id, client_record_id::text, NULL,
       had_first_pickup, had_longest_activity, had_screen_time_update FROM public.v17_screen_time_identity;
