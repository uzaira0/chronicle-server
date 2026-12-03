-- iOS Screen Time record schema 2 (ScreenTimeUsageEnvelope.MAX_SCHEMA_VERSION): the hour totals DeviceActivity
-- reports beside its per-app and per-domain rows.
--   row_kind 'deviceHour'   one row per hour for the whole phone: duration_seconds = ActivitySegment.totalActivityDuration,
--                           with first_pickup_at, longest_activity_start/end and pickups_without_app_count; no labels.
--   row_kind 'categoryHour' one row per category per hour: category_name + CategoryActivity.totalActivityDuration.
--   screen_time_updated_at  DeviceActivityData.lastUpdatedDate of the capture, on every schema-2 row.
--   device_model            DeviceActivityData.Device.Model ("iPhone", "iPad", ...), on every schema-2 row.
-- Rhizome creates the columns itself on a fresh install (ChroniclePostgresTables.IOS_SCREEN_TIME_USAGE); an upgraded
-- install gets them here, so every ADD COLUMN tolerates an existing column. Every existing row keeps NULLs.
SET LOCAL search_path = public, pg_catalog;

ALTER TABLE public.ios_screen_time_usage
    ADD COLUMN IF NOT EXISTS first_pickup_at timestamp with time zone,
    ADD COLUMN IF NOT EXISTS longest_activity_start timestamp with time zone,
    ADD COLUMN IF NOT EXISTS longest_activity_end timestamp with time zone,
    ADD COLUMN IF NOT EXISTS pickups_without_app_count integer,
    ADD COLUMN IF NOT EXISTS screen_time_updated_at timestamp with time zone,
    ADD COLUMN IF NOT EXISTS device_model text;

-- The new columns are NULL on every existing row, so validation finds nothing to refuse.
ALTER TABLE public.ios_screen_time_usage ADD CONSTRAINT ios_screen_time_usage_device_hour_values_chk CHECK (
    (row_kind = 'deviceHour'::text) OR (
        (first_pickup_at IS NULL) AND (longest_activity_start IS NULL) AND (longest_activity_end IS NULL)
        AND (pickups_without_app_count IS NULL)
    )
) NOT VALID;
ALTER TABLE public.ios_screen_time_usage VALIDATE CONSTRAINT ios_screen_time_usage_device_hour_values_chk;
ALTER TABLE public.ios_screen_time_usage ADD CONSTRAINT ios_screen_time_usage_pickups_without_app_chk CHECK (
    (pickups_without_app_count IS NULL) OR (pickups_without_app_count >= 0)
) NOT VALID;
ALTER TABLE public.ios_screen_time_usage VALIDATE CONSTRAINT ios_screen_time_usage_pickups_without_app_chk;
ALTER TABLE public.ios_screen_time_usage ADD CONSTRAINT ios_screen_time_usage_longest_activity_chk CHECK (
    ((longest_activity_start IS NULL) = (longest_activity_end IS NULL))
    AND ((longest_activity_start IS NULL) OR (longest_activity_end > longest_activity_start))
) NOT VALID;
ALTER TABLE public.ios_screen_time_usage VALIDATE CONSTRAINT ios_screen_time_usage_longest_activity_chk;

COMMENT ON COLUMN public.ios_screen_time_usage.first_pickup_at IS 'deviceHour rows only: ActivitySegment.firstPickup.';
COMMENT ON COLUMN public.ios_screen_time_usage.longest_activity_start IS 'deviceHour rows only: start of ActivitySegment.longestActivity.';
COMMENT ON COLUMN public.ios_screen_time_usage.longest_activity_end IS 'deviceHour rows only: end of ActivitySegment.longestActivity; after its start.';
COMMENT ON COLUMN public.ios_screen_time_usage.pickups_without_app_count IS 'deviceHour rows only: ActivitySegment.totalPickupsWithoutApplicationActivity, cumulative within the hour.';
COMMENT ON COLUMN public.ios_screen_time_usage.screen_time_updated_at IS 'DeviceActivityData.lastUpdatedDate of the capture that produced the row (record schema 2).';
COMMENT ON COLUMN public.ios_screen_time_usage.device_model IS 'DeviceActivityData.Device.Model of the capture: iPhone, iPad, or another model name (record schema 2).';

-- screen_time_usage_deltas (as V6 left it) gains entity keys for the hour totals ('(device)' for a device hour, the
-- category for a category hour) and appends the device-hour values. Every existing column keeps its name, type,
-- position and meaning for application and webDomain rows, except one: an app_name equal to the bundle id now counts
-- as no app_name. App versions before record schema 2 sent the bundle id as the name when Apple gave none; later
-- versions send no name then, and the phone re-reads the last day on every run, so after an update one app hour
-- arrives under both labels. The series are therefore keyed by the labels with that name read as NULL
-- (window_app_label) instead of capture_labels_hash, which keeps those captures in one series of the same cumulative
-- total. Sequence ordering within a generation and capture-order tie breaks stay as V6 defined them.
CREATE OR REPLACE VIEW public.screen_time_usage_deltas WITH (security_invoker='true') AS
 WITH raw_snapshots AS (
         SELECT ios_screen_time_usage.study_id,
            ios_screen_time_usage.participant_id,
            ios_screen_time_usage.random_device_id AS device_key,
            ios_screen_time_usage.record_id,
            ios_screen_time_usage.capture_order,
            ios_screen_time_usage.capture_sequence_generation,
            ios_screen_time_usage.capture_sequence,
            ios_screen_time_usage.captured_at,
            ios_screen_time_usage.observation_start AS bucket_start_utc,
            ios_screen_time_usage.observation_end AS bucket_end_utc,
            ios_screen_time_usage.timezone AS source_timezone,
            ios_screen_time_usage.row_kind,
            ios_screen_time_usage.capture_labels_hash,
            NULLIF(ios_screen_time_usage.app_name, ios_screen_time_usage.bundle_identifier) AS window_app_label,
                CASE ios_screen_time_usage.row_kind
                    WHEN 'application'::text THEN COALESCE(NULLIF(ios_screen_time_usage.bundle_identifier, ''::text), NULLIF(ios_screen_time_usage.app_name, ''::text))
                    WHEN 'webDomain'::text THEN ios_screen_time_usage.web_domain
                    WHEN 'deviceHour'::text THEN '(device)'::text
                    WHEN 'categoryHour'::text THEN NULLIF(ios_screen_time_usage.category_name, ''::text)
                    ELSE NULL::text
                END AS entity_key,
            ios_screen_time_usage.app_name AS app_label,
            ios_screen_time_usage.bundle_identifier,
            ios_screen_time_usage.web_domain,
            ios_screen_time_usage.category_name AS source_category,
            (ios_screen_time_usage.duration_seconds)::double precision AS cumulative_usage_seconds,
            ios_screen_time_usage.notification_count AS cumulative_notification_count,
            ios_screen_time_usage.pickup_count AS cumulative_pickup_count,
            LEAST(ios_screen_time_usage.observation_end, GREATEST(ios_screen_time_usage.observation_start, ios_screen_time_usage.captured_at)) AS effective_capture_at,
            ios_screen_time_usage.first_pickup_at,
            ios_screen_time_usage.longest_activity_start,
            ios_screen_time_usage.longest_activity_end,
            ios_screen_time_usage.pickups_without_app_count AS cumulative_pickups_without_app_count,
            ios_screen_time_usage.screen_time_updated_at,
            ios_screen_time_usage.device_model
           FROM public.ios_screen_time_usage
          WHERE ((EXTRACT(epoch FROM (ios_screen_time_usage.observation_end - ios_screen_time_usage.observation_start)) >= (3540)::numeric) AND (EXTRACT(epoch FROM (ios_screen_time_usage.observation_end - ios_screen_time_usage.observation_start)) <= (3660)::numeric))
        ), generation_candidates AS (
         SELECT raw_snapshots.*,
            row_number() OVER (
                PARTITION BY study_id, participant_id, device_key, bucket_start_utc, bucket_end_utc,
                                 row_kind, window_app_label, bundle_identifier, web_domain, source_category, effective_capture_at, capture_sequence_generation
                ORDER BY capture_sequence DESC NULLS LAST, captured_at DESC, capture_order DESC
            ) AS generation_rank
           FROM raw_snapshots
          WHERE entity_key IS NOT NULL AND cumulative_usage_seconds IS NOT NULL AND cumulative_usage_seconds >= 0
        ), ranked_snapshots AS (
         SELECT generation_candidates.*,
            row_number() OVER (
                PARTITION BY study_id, participant_id, device_key, bucket_start_utc, bucket_end_utc,
                                 row_kind, window_app_label, bundle_identifier, web_domain, source_category, effective_capture_at
                ORDER BY captured_at DESC, capture_order DESC
            ) AS correction_rank
           FROM generation_candidates
          WHERE generation_rank = 1
        ), ordered_snapshots AS (
         SELECT ranked_snapshots.study_id,
            ranked_snapshots.participant_id,
            ranked_snapshots.device_key,
            ranked_snapshots.record_id,
            ranked_snapshots.captured_at,
            ranked_snapshots.bucket_start_utc,
            ranked_snapshots.bucket_end_utc,
            ranked_snapshots.source_timezone,
            ranked_snapshots.row_kind,
            ranked_snapshots.entity_key,
            ranked_snapshots.app_label,
            ranked_snapshots.bundle_identifier,
            ranked_snapshots.web_domain,
            ranked_snapshots.source_category,
            ranked_snapshots.cumulative_usage_seconds,
            ranked_snapshots.cumulative_notification_count,
            ranked_snapshots.cumulative_pickup_count,
            ranked_snapshots.effective_capture_at,
            ranked_snapshots.correction_rank,
            ranked_snapshots.first_pickup_at,
            ranked_snapshots.longest_activity_start,
            ranked_snapshots.longest_activity_end,
            ranked_snapshots.cumulative_pickups_without_app_count,
            ranked_snapshots.screen_time_updated_at,
            ranked_snapshots.device_model,
            lag(ranked_snapshots.effective_capture_at) OVER snapshot_order AS previous_effective_capture_at,
            lag(ranked_snapshots.cumulative_usage_seconds) OVER snapshot_order AS previous_usage_seconds,
            lag(ranked_snapshots.cumulative_notification_count) OVER snapshot_order AS previous_notification_count,
            lag(ranked_snapshots.cumulative_pickup_count) OVER snapshot_order AS previous_pickup_count,
            lag(ranked_snapshots.cumulative_pickups_without_app_count) OVER snapshot_order AS previous_pickups_without_app_count
           FROM ranked_snapshots
          WHERE (ranked_snapshots.correction_rank = 1)
          WINDOW snapshot_order AS (PARTITION BY ranked_snapshots.study_id, ranked_snapshots.participant_id, ranked_snapshots.device_key, ranked_snapshots.bucket_start_utc, ranked_snapshots.bucket_end_utc, ranked_snapshots.row_kind, ranked_snapshots.window_app_label, ranked_snapshots.bundle_identifier, ranked_snapshots.web_domain, ranked_snapshots.source_category ORDER BY ranked_snapshots.effective_capture_at, ranked_snapshots.record_id)
        )
 SELECT study_id,
    participant_id,
    device_key,
    row_kind,
    entity_key,
    app_label,
    bundle_identifier,
    web_domain,
    source_category,
    source_timezone,
    record_id,
    captured_at,
    bucket_start_utc,
    bucket_end_utc,
    COALESCE(previous_effective_capture_at, bucket_start_utc) AS interval_start_utc,
    effective_capture_at AS interval_end_utc,
    (EXTRACT(epoch FROM (effective_capture_at - COALESCE(previous_effective_capture_at, bucket_start_utc))))::double precision AS interval_seconds,
    cumulative_usage_seconds,
        CASE
            WHEN (previous_usage_seconds IS NULL) THEN cumulative_usage_seconds
            WHEN (cumulative_usage_seconds >= previous_usage_seconds) THEN (cumulative_usage_seconds - previous_usage_seconds)
            ELSE NULL::double precision
        END AS usage_delta_seconds,
    cumulative_notification_count,
        CASE
            WHEN (cumulative_notification_count IS NULL) THEN NULL::integer
            WHEN (previous_notification_count IS NULL) THEN cumulative_notification_count
            WHEN (cumulative_notification_count >= previous_notification_count) THEN (cumulative_notification_count - previous_notification_count)
            ELSE NULL::integer
        END AS notification_delta_count,
    cumulative_pickup_count,
        CASE
            WHEN (cumulative_pickup_count IS NULL) THEN NULL::integer
            WHEN (previous_pickup_count IS NULL) THEN cumulative_pickup_count
            WHEN (cumulative_pickup_count >= previous_pickup_count) THEN (cumulative_pickup_count - previous_pickup_count)
            ELSE NULL::integer
        END AS pickup_delta_count,
        CASE
            WHEN ((previous_usage_seconds IS NOT NULL) AND (cumulative_usage_seconds < previous_usage_seconds)) THEN 'counter_decreased'::text
            WHEN ((previous_notification_count IS NOT NULL) AND (cumulative_notification_count < previous_notification_count)) THEN 'counter_decreased'::text
            WHEN ((previous_pickup_count IS NOT NULL) AND (cumulative_pickup_count < previous_pickup_count)) THEN 'counter_decreased'::text
            WHEN ((previous_pickups_without_app_count IS NOT NULL) AND (cumulative_pickups_without_app_count < previous_pickups_without_app_count)) THEN 'counter_decreased'::text
            ELSE 'ok'::text
        END AS delta_status,
    first_pickup_at,
    longest_activity_start,
    longest_activity_end,
    cumulative_pickups_without_app_count,
        CASE
            WHEN (cumulative_pickups_without_app_count IS NULL) THEN NULL::integer
            WHEN (previous_pickups_without_app_count IS NULL) THEN cumulative_pickups_without_app_count
            WHEN (cumulative_pickups_without_app_count >= previous_pickups_without_app_count) THEN (cumulative_pickups_without_app_count - previous_pickups_without_app_count)
            ELSE NULL::integer
        END AS pickups_without_app_delta_count,
    screen_time_updated_at,
    device_model
   FROM ordered_snapshots
  WHERE (effective_capture_at > COALESCE(previous_effective_capture_at, bucket_start_utc));

COMMENT ON VIEW public.screen_time_usage_deltas IS 'UTC-safe intervals and deltas derived from raw cumulative hourly iOS DeviceActivity snapshots: application, webDomain, deviceHour (entity (device)) and categoryHour (entity = category) rows; malformed non-hourly rows remain raw in ios_screen_time_usage but are excluded here.';
COMMENT ON COLUMN public.screen_time_usage_deltas.delta_status IS 'ok, or counter_decreased when an Apple cumulative counter (usage, notifications, pickups, pickups without app activity) moved backward; affected negative deltas are NULL.';
COMMENT ON COLUMN public.screen_time_usage_deltas.pickups_without_app_delta_count IS 'deviceHour rows only: pickups without app activity since the previous capture of the hour.';
