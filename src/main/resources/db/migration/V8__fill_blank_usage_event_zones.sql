-- Android build 92 uploaded usage events with a blank time zone. The one rule for a blank zone: the same
-- participant's nearest-in-time recorded zone, else the study time zone, else UTC (the study default).
-- The table has no device column, so the participant is the scope; lifecycle rows share the table and count
-- as recorded zones. Ingest calls this function for every stored batch; this migration fills stored rows.
CREATE FUNCTION public.chronicle_fill_blank_usage_zones(
    fill_study_ids text[], fill_participant_ids text[], fill_from timestamptz, fill_to timestamptz
) RETURNS bigint
    LANGUAGE sql
    SET search_path TO 'pg_catalog', 'public'
AS $$
    WITH blank AS (
        SELECT event.ctid AS row_id,
               COALESCE(
                   (SELECT nearest.timezone
                    FROM ((SELECT recorded.timezone, event.event_timestamp - recorded.event_timestamp AS gap, 0 AS side
                           FROM public.chronicle_usage_events recorded
                           WHERE recorded.study_id = event.study_id AND recorded.participant_id = event.participant_id
                             AND recorded.event_timestamp <= event.event_timestamp AND recorded.timezone <> ''
                           ORDER BY recorded.event_timestamp DESC LIMIT 1)
                          UNION ALL
                          (SELECT recorded.timezone, recorded.event_timestamp - event.event_timestamp, 1
                           FROM public.chronicle_usage_events recorded
                           WHERE recorded.study_id = event.study_id AND recorded.participant_id = event.participant_id
                             AND recorded.event_timestamp > event.event_timestamp AND recorded.timezone <> ''
                           ORDER BY recorded.event_timestamp LIMIT 1)) nearest
                    ORDER BY nearest.gap, nearest.side LIMIT 1),
                   (SELECT NULLIF(study.settings -> 'TimeUseDiary' ->> 'timeZone', '')
                    FROM public.studies study WHERE study.study_id = event.study_id::uuid),
                   'UTC') AS zone
        FROM public.chronicle_usage_events event
        WHERE event.study_id = ANY(fill_study_ids) AND event.participant_id = ANY(fill_participant_ids)
          AND event.event_timestamp BETWEEN fill_from AND fill_to AND event.timezone = ''
          AND public.chronicle_participant_mutation_allowed(event.study_id, event.participant_id)
    ), filled AS (
        UPDATE public.chronicle_usage_events event SET timezone = blank.zone
        FROM blank
        WHERE event.ctid = blank.row_id
          -- The identity constraint includes the zone: a row equal but for its zone in the same upload stays blank.
          AND NOT EXISTS (
              SELECT 1 FROM public.chronicle_usage_events same
              WHERE same.study_id = event.study_id AND same.participant_id = event.participant_id
                AND same.app_package_name = event.app_package_name
                AND same.activity_class IS NOT DISTINCT FROM event.activity_class
                AND same.interaction_type = event.interaction_type
                AND same.event_type IS NOT DISTINCT FROM event.event_type
                AND same.event_timestamp = event.event_timestamp AND same.timezone = blank.zone
                AND same.username = event.username AND same.application_label = event.application_label
                AND same.uploaded_at = event.uploaded_at)
        RETURNING 1
    )
    SELECT count(*) FROM filled
$$;

DO $$
DECLARE
    scope record;
    filled bigint := 0;
BEGIN
    -- Row security would otherwise hide rows from a non-superuser migration owner.
    PERFORM set_config('app.is_admin', 'true', true);
    SELECT array_agg(DISTINCT study_id::text) AS studies, array_agg(DISTINCT participant_id) AS participants,
           min(event_timestamp) AS first_at, max(event_timestamp) AS last_at
    INTO scope
    FROM public.chronicle_usage_events WHERE timezone = '';
    IF scope.studies IS NOT NULL THEN
        filled := public.chronicle_fill_blank_usage_zones(scope.studies, scope.participants, scope.first_at, scope.last_at);
    END IF;
    RAISE NOTICE 'Filled % blank Android usage-event time zones', filled;
END
$$;
