-- chronicle:destructive-approved Replace the capture uniqueness rule without deleting or changing stored observations.
ALTER TABLE public.ios_screen_time_usage
    ADD COLUMN capture_sequence_generation uuid,
    ADD COLUMN capture_sequence bigint,
    ADD CONSTRAINT ios_screen_time_usage_capture_sequence_check CHECK (
        (capture_sequence_generation IS NULL AND capture_sequence IS NULL)
        OR (capture_sequence_generation IS NOT NULL AND capture_sequence IS NOT NULL AND capture_sequence > 0)
    ),
    DROP CONSTRAINT ios_screen_time_usage_capture_key;

CREATE UNIQUE INDEX ios_screen_time_usage_capture_key ON public.ios_screen_time_usage
    (study_id, participant_id, random_device_id, row_kind, capture_labels_hash, observation_start,
     observation_end, captured_at, timezone, duration_seconds, notification_count, pickup_count)
    NULLS NOT DISTINCT WHERE capture_sequence_generation IS NULL;

CREATE UNIQUE INDEX ios_screen_time_usage_sequenced_record_key ON public.ios_screen_time_usage
    (study_id, participant_id, random_device_id, record_id)
    WHERE capture_sequence_generation IS NOT NULL;

-- Use source sequence only inside one generation, and the legacy rule across incomparable generations.
-- Sequence cannot assign UTC times to partial-hour deltas. Keep placement on the recorded capture times.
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
                CASE ios_screen_time_usage.row_kind
                    WHEN 'application'::text THEN COALESCE(NULLIF(ios_screen_time_usage.bundle_identifier, ''::text), NULLIF(ios_screen_time_usage.app_name, ''::text))
                    WHEN 'webDomain'::text THEN ios_screen_time_usage.web_domain
                    ELSE NULL::text
                END AS entity_key,
            ios_screen_time_usage.app_name AS app_label,
            ios_screen_time_usage.bundle_identifier,
            ios_screen_time_usage.web_domain,
            ios_screen_time_usage.category_name AS source_category,
            (ios_screen_time_usage.duration_seconds)::double precision AS cumulative_usage_seconds,
            ios_screen_time_usage.notification_count AS cumulative_notification_count,
            ios_screen_time_usage.pickup_count AS cumulative_pickup_count,
            LEAST(ios_screen_time_usage.observation_end, GREATEST(ios_screen_time_usage.observation_start, ios_screen_time_usage.captured_at)) AS effective_capture_at
           FROM public.ios_screen_time_usage
          WHERE ((EXTRACT(epoch FROM (ios_screen_time_usage.observation_end - ios_screen_time_usage.observation_start)) >= (3540)::numeric) AND (EXTRACT(epoch FROM (ios_screen_time_usage.observation_end - ios_screen_time_usage.observation_start)) <= (3660)::numeric))
        ), generation_candidates AS (
         SELECT raw_snapshots.*,
            row_number() OVER (
                PARTITION BY study_id, participant_id, device_key, bucket_start_utc, bucket_end_utc,
                                 row_kind, capture_labels_hash, effective_capture_at, capture_sequence_generation
                ORDER BY capture_sequence DESC NULLS LAST, captured_at DESC, capture_order DESC
            ) AS generation_rank
           FROM raw_snapshots
          WHERE entity_key IS NOT NULL AND cumulative_usage_seconds IS NOT NULL AND cumulative_usage_seconds >= 0
        ), ranked_snapshots AS (
         SELECT generation_candidates.*,
            row_number() OVER (
                PARTITION BY study_id, participant_id, device_key, bucket_start_utc, bucket_end_utc,
                                 row_kind, capture_labels_hash, effective_capture_at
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
            lag(ranked_snapshots.effective_capture_at) OVER snapshot_order AS previous_effective_capture_at,
            lag(ranked_snapshots.cumulative_usage_seconds) OVER snapshot_order AS previous_usage_seconds,
            lag(ranked_snapshots.cumulative_notification_count) OVER snapshot_order AS previous_notification_count,
            lag(ranked_snapshots.cumulative_pickup_count) OVER snapshot_order AS previous_pickup_count
           FROM ranked_snapshots
          WHERE (ranked_snapshots.correction_rank = 1)
          WINDOW snapshot_order AS (PARTITION BY ranked_snapshots.study_id, ranked_snapshots.participant_id, ranked_snapshots.device_key, ranked_snapshots.bucket_start_utc, ranked_snapshots.bucket_end_utc, ranked_snapshots.row_kind, ranked_snapshots.capture_labels_hash ORDER BY ranked_snapshots.effective_capture_at, ranked_snapshots.record_id)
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
            ELSE 'ok'::text
        END AS delta_status
   FROM ordered_snapshots
  WHERE (effective_capture_at > COALESCE(previous_effective_capture_at, bucket_start_utc));

COMMENT ON COLUMN public.screen_time_usage_deltas.source_timezone IS
    'Time zone the device recorded with the capture (ios_screen_time_usage.timezone).';
