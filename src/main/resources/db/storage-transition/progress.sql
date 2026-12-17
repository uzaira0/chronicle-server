-- Offline only. Never use a completed scan as authorization to activate this database.
CREATE TABLE chronicle_v17.conversion (
    singleton boolean PRIMARY KEY DEFAULT true CHECK (singleton),
    source_system text NOT NULL,
    target_system text NOT NULL CHECK (target_system <> source_system),
    inventory jsonb NOT NULL,
    last_source text COLLATE "C" NOT NULL DEFAULT '',
    last_key bigint NOT NULL DEFAULT 0 CHECK (last_key >= 0)
) USING tde_heap;

-- One work item per original observation, or per complete capture for sensors.
-- Rows without evidence remain in the independent unresolved inventory.
CREATE VIEW chronicle_v17.conversion_work (source, legacy_row_id) WITH (security_invoker = true) AS
    SELECT source COLLATE "C", legacy_row_id FROM public.v17_record_evidence
    UNION ALL SELECT 'chronicle_usage_events', legacy_row_id FROM public.v17_usage_evidence
    UNION ALL SELECT 'ios_screen_time_usage', legacy_row_id FROM public.v17_screen_time_evidence
    UNION ALL SELECT 'upload_diagnostics', legacy_row_id FROM public.v17_diagnostic_evidence
    UNION ALL SELECT 'android_sensor_data', first_row_id FROM public.v17_sensor_evidence WHERE original_position = 0;

REVOKE ALL ON chronicle_v17.conversion, chronicle_v17.conversion_work
    FROM PUBLIC, chronicle, chronicle_app, chronicle_admin, chronicle_maintenance;
