-- chronicle:destructive-approved Replace global Android usage indexes and retire the old drain function without rewriting any rows.
-- Use the migration session's timeout policy while the updater fences application writers.
SET LOCAL lock_timeout = 0;
SET LOCAL statement_timeout = 0;

-- A fresh install already has these columns: the framework definition (PostgresEventTables.CHRONICLE_USAGE_EVENTS)
-- creates them before Flyway runs. An upgraded install gets them here.
ALTER TABLE public.chronicle_usage_events
    ADD COLUMN IF NOT EXISTS random_device_id uuid,
    -- The CHECK admits only NULL or the fixed version 2 and rolls back with the columns.
    -- squawk-ignore prefer-bigint-over-smallint
    ADD COLUMN IF NOT EXISTS usage_identity_version smallint,
    ADD COLUMN IF NOT EXISTS uncertain_reread boolean,
    ADD CONSTRAINT chronicle_usage_events_capture_identity CHECK (
        (usage_identity_version IS NULL AND uncertain_reread IS NULL)
        OR (usage_identity_version IS NOT NULL AND usage_identity_version = 2
            AND random_device_id IS NOT NULL AND client_event_id IS NOT NULL AND uncertain_reread IS NOT NULL)
    ) NOT VALID;

-- The updater fences writes while the new indexes and retired ones swap in the same transaction.
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX chronicle_usage_events_modern_identity_idx ON public.chronicle_usage_events
    (study_id, participant_id, random_device_id, (client_event_id::uuid))
    WHERE usage_identity_version = 2;

-- The updater fences writes while the new indexes and retired ones swap in the same transaction.
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX chronicle_usage_events_legacy_client_event_idx ON public.chronicle_usage_events
    (study_id, participant_id, random_device_id, client_event_id) NULLS NOT DISTINCT
    WHERE usage_identity_version IS NULL AND client_event_id IS NOT NULL;

-- The updater fences writes while the new indexes and retired ones swap in the same transaction.
-- squawk-ignore require-concurrent-index-creation
CREATE UNIQUE INDEX chronicle_usage_events_legacy_receipt_idx ON public.chronicle_usage_events
    (study_id, participant_id, random_device_id, app_package_name, activity_class, interaction_type,
     event_type, event_timestamp, timezone, username, application_label, uploaded_at) NULLS NOT DISTINCT
    WHERE usage_identity_version IS NULL;

ALTER TABLE public.chronicle_usage_events DROP CONSTRAINT chronicle_usage_events_identity;
-- Keep the old index on rollback if any later part of the replacement fails.
-- squawk-ignore require-concurrent-index-deletion
DROP INDEX public.chronicle_usage_events_client_event_idx;

-- No device can be assigned to a stored historical row. Preserve its first receipt when a known-device
-- legacy upload could be its retry. Use the two legacy indexes for the exact and logical lookups.
CREATE FUNCTION public.chronicle_keep_unknown_android_usage_receipt() RETURNS trigger
    LANGUAGE plpgsql
    SET search_path TO 'pg_catalog', 'public'
AS $$
BEGIN
    IF (NEW.client_event_id IS NOT NULL AND EXISTS (
        SELECT 1 FROM public.chronicle_usage_events historical
        WHERE historical.study_id = NEW.study_id AND historical.participant_id = NEW.participant_id
          AND historical.random_device_id IS NULL AND historical.usage_identity_version IS NULL
          AND historical.client_event_id = NEW.client_event_id AND historical.client_event_id IS NOT NULL
    )) OR EXISTS (
        SELECT 1 FROM public.chronicle_usage_events historical
        WHERE historical.study_id = NEW.study_id AND historical.participant_id = NEW.participant_id
          AND historical.random_device_id IS NULL AND historical.usage_identity_version IS NULL
          AND historical.app_package_name = NEW.app_package_name
          AND historical.activity_class IS NOT DISTINCT FROM NEW.activity_class
          AND historical.interaction_type = NEW.interaction_type AND historical.event_type IS NOT DISTINCT FROM NEW.event_type
          AND historical.event_timestamp = NEW.event_timestamp AND historical.timezone = NEW.timezone
          AND historical.username = NEW.username AND historical.application_label = NEW.application_label
          AND historical.uploaded_at = NEW.uploaded_at
    ) THEN
        RAISE WARNING USING ERRCODE = 'CH013', MESSAGE = 'Kept an ambiguous historical Android usage receipt';
        RETURN NULL;
    END IF;
    RETURN NEW;
END
$$;

CREATE TRIGGER chronicle_keep_unknown_android_usage_receipt
    BEFORE INSERT ON public.chronicle_usage_events
    FOR EACH ROW WHEN (NEW.usage_identity_version IS NULL AND NEW.random_device_id IS NOT NULL)
    EXECUTE FUNCTION public.chronicle_keep_unknown_android_usage_receipt();

-- The released mover calls this signature before its unscoped logical delete. Removing it makes an old
-- mover fail inside the transaction that claimed the upload, so the claim and any inserts roll back.
-- squawk-ignore ban-drop-function
DROP FUNCTION public.chronicle_fill_blank_usage_zones(text[], text[], timestamptz, timestamptz);

CREATE FUNCTION public.chronicle_fill_scoped_usage_zones(
    fill_study_id text, fill_participant_id text, fill_device_id uuid,
    fill_from timestamptz, fill_to timestamptz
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
                             AND (event.random_device_id IS NULL OR recorded.random_device_id = event.random_device_id)
                             AND recorded.event_timestamp <= event.event_timestamp AND recorded.timezone <> ''
                           ORDER BY recorded.event_timestamp DESC LIMIT 1)
                          UNION ALL
                          (SELECT recorded.timezone, recorded.event_timestamp - event.event_timestamp, 1
                           FROM public.chronicle_usage_events recorded
                           WHERE recorded.study_id = event.study_id AND recorded.participant_id = event.participant_id
                             AND (event.random_device_id IS NULL OR recorded.random_device_id = event.random_device_id)
                             AND recorded.event_timestamp > event.event_timestamp AND recorded.timezone <> ''
                           ORDER BY recorded.event_timestamp LIMIT 1)) nearest
                    ORDER BY nearest.gap, nearest.side LIMIT 1),
                   (SELECT NULLIF(study.settings -> 'TimeUseDiary' ->> 'timeZone', '')
                    FROM public.studies study WHERE study.study_id = event.study_id::uuid),
                   'UTC') AS zone
        FROM public.chronicle_usage_events event
        WHERE event.study_id = fill_study_id AND event.participant_id = fill_participant_id
          AND event.random_device_id IS NOT DISTINCT FROM fill_device_id
          AND event.usage_identity_version IS NULL
          AND event.event_timestamp BETWEEN fill_from AND fill_to AND event.timezone = ''
          AND public.chronicle_participant_mutation_allowed(event.study_id, event.participant_id)
    ), filled AS (
        UPDATE public.chronicle_usage_events event SET timezone = blank.zone
        FROM blank
        WHERE event.ctid = blank.row_id
          -- An equal legacy receipt with the target zone already owns this key.
          AND NOT EXISTS (
              SELECT 1 FROM public.chronicle_usage_events same
              WHERE same.study_id = event.study_id AND same.participant_id = event.participant_id
                AND same.random_device_id IS NOT DISTINCT FROM event.random_device_id
                AND same.usage_identity_version IS NULL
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
