-- Class B device records. The PK groups records by stream and then by the identity
-- time in the UUID. Health, network and diagnostic rereads use the window start.
CREATE TABLE public.screen_time_items (
    stream_id bigint NOT NULL REFERENCES public.streams,
    screen_time_item_id integer GENERATED ALWAYS AS IDENTITY,
    row_kind smallint NOT NULL,
    app_name text COLLATE "C",
    bundle_identifier text COLLATE "C",
    web_domain text COLLATE "C",
    category_name text COLLATE "C",
    PRIMARY KEY (stream_id, screen_time_item_id),
    UNIQUE NULLS NOT DISTINCT (stream_id, row_kind, app_name, bundle_identifier, web_domain, category_name)
) USING tde_heap;

CREATE TABLE public.android_battery_readings (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    battery_level integer NOT NULL CHECK (battery_level >= 0),
    battery_scale integer NOT NULL CHECK (battery_scale > 0),
    temperature_deci_c integer,
    voltage_millivolts integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    charging_state smallint NOT NULL,
    plug_type smallint,
    health smallint,
    -- What produced the row: the scheduled sample (1) or a change timed when it happened (battery_telemetry.trigger).
    trigger smallint NOT NULL DEFAULT 1,
    is_low_power_mode boolean,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_interaction_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    event_uptime_millis bigint,
    dwell_since_previous_millis bigint,
    normalized_x double precision,
    normalized_y double precision,
    scroll_velocity_x_pixels_per_second double precision,
    scroll_velocity_y_pixels_per_second double precision,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    display_id integer,
    scroll_delta_x_pixels integer,
    scroll_delta_y_pixels integer,
    grid_rows integer NOT NULL,
    grid_cols integer NOT NULL,
    grid_row integer NOT NULL,
    grid_col integer NOT NULL,
    node_bounds_left_pixels integer,
    node_bounds_top_pixels integer,
    node_bounds_right_pixels integer,
    node_bounds_bottom_pixels integer,
    raw_x_pixels integer,
    raw_y_pixels integer,
    screen_width_pixels integer,
    screen_height_pixels integer,
    orientation integer,
    screen_density_dpi integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL,
    position_source smallint,
    is_scroll_reversed boolean,
    episode_id text,
    element_role text NOT NULL,
    foreground_package text NOT NULL,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_audio_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    media_volume integer,
    media_volume_max integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL,
    content_type smallint,
    playback_state smallint,
    ringer_mode smallint,
    is_audio_active boolean NOT NULL,
    is_route_connected boolean,
    is_dnd_active boolean,
    is_call_active boolean,
    audio_package text,
    output_route text,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_audio_content_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    duration_millis bigint,
    position_millis bigint,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    audio_package text NOT NULL,
    title text,
    artist text,
    album text,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_notification_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    importance integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL,
    is_ongoing boolean,
    package_name text NOT NULL,
    category text,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_sleep_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    segment_start_at timestamptz CHECK (isfinite(segment_start_at)),
    segment_end_at timestamptz CHECK (isfinite(segment_end_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    segment_start_offset_seconds integer CHECK (segment_start_offset_seconds BETWEEN -64800 AND 64800),
    segment_end_offset_seconds integer CHECK (segment_end_offset_seconds BETWEEN -64800 AND 64800),
    confidence_percent integer,
    light_level integer,
    motion_level integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL,
    segment_start_ns smallint CHECK (segment_start_ns BETWEEN 0 AND 999),
    segment_end_ns smallint CHECK (segment_end_ns BETWEEN 0 AND 999),
    segment_status smallint,
    CHECK (num_nonnulls(segment_start_at, segment_start_offset_seconds, segment_start_ns) IN (0, 3)),
    CHECK (num_nonnulls(segment_end_at, segment_end_offset_seconds, segment_end_ns) IN (0, 3)),
    CHECK ((segment_start_at, segment_start_ns) <= (segment_end_at, segment_end_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_activity_recognition_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    confidence_percent integer NOT NULL,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    activity_type smallint NOT NULL,
    transition_type smallint,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_health_metrics (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    metric_value double precision NOT NULL,
    period_start_at timestamptz NOT NULL CHECK (isfinite(period_start_at)),
    period_end_at timestamptz NOT NULL CHECK (isfinite(period_end_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    period_start_offset_seconds integer NOT NULL CHECK (period_start_offset_seconds BETWEEN -64800 AND 64800),
    period_end_offset_seconds integer NOT NULL CHECK (period_end_offset_seconds BETWEEN -64800 AND 64800),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    metric_type smallint NOT NULL,
    period_start_ns smallint NOT NULL CHECK (period_start_ns BETWEEN 0 AND 999),
    period_end_ns smallint NOT NULL CHECK (period_end_ns BETWEEN 0 AND 999),
    unit text NOT NULL,
    source_package text,
    CHECK ((period_start_at, period_start_ns) <= (period_end_at, period_end_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', period_start_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_connectivity_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL,
    transport smallint NOT NULL,
    is_connected boolean NOT NULL,
    is_metered boolean,
    is_validated boolean,
    -- AIRPLANE_MODE_CHANGED rows carry the new state; every other row leaves it empty.
    is_airplane_mode boolean,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_network_usage_buckets (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    rx_bytes bigint NOT NULL,
    tx_bytes bigint NOT NULL,
    bucket_start_at timestamptz NOT NULL CHECK (isfinite(bucket_start_at)),
    bucket_end_at timestamptz NOT NULL CHECK (isfinite(bucket_end_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    bucket_start_offset_seconds integer NOT NULL CHECK (bucket_start_offset_seconds BETWEEN -64800 AND 64800),
    bucket_end_offset_seconds integer NOT NULL CHECK (bucket_end_offset_seconds BETWEEN -64800 AND 64800),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    network_type smallint NOT NULL,
    bucket_start_ns smallint NOT NULL CHECK (bucket_start_ns BETWEEN 0 AND 999),
    bucket_end_ns smallint NOT NULL CHECK (bucket_end_ns BETWEEN 0 AND 999),
    package_name text NOT NULL,
    CHECK ((bucket_start_at, bucket_start_ns) <= (bucket_end_at, bucket_end_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', bucket_start_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.android_settings_snapshots (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    storage_free_bytes bigint,
    storage_total_bytes bigint,
    font_scale double precision,
    screen_timeout_millis bigint,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    screen_brightness integer,
    media_volume integer,
    media_volume_max integer,
    ring_volume integer,
    ring_volume_max integer,
    notification_volume integer,
    notification_volume_max integer,
    alarm_volume integer,
    alarm_volume_max integer,
    screen_width_pixels integer,
    screen_height_pixels integer,
    screen_density_dpi integer,
    screen_xdpi real,
    screen_ydpi real,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    thermal_status smallint,
    ringer_mode smallint,
    -- Settings History: what produced the row (device_settings.trigger) and the screen rotation; the fields added
    -- for the separated data types sit with the columns of their width.
    trigger smallint NOT NULL DEFAULT 1,
    display_rotation smallint CHECK (display_rotation BETWEEN 0 AND 3),
    is_dark_mode boolean,
    is_accessibility_enabled boolean,
    is_dnd_active boolean,
    is_battery_saver boolean,
    is_auto_rotate boolean,
    is_location_enabled boolean,
    is_screen_brightness_auto boolean,
    is_stay_awake_while_charging boolean,
    is_auto_time boolean,
    is_auto_time_zone boolean,
    is_screen_lock_set boolean,
    is_chronicle_battery_optimized boolean,
    is_data_saver_enabled boolean,
    -- The configuration fields a usage-log type 5 entry changed.
    configuration_changes text[],
    home_screen_app text,
    CHECK ((trigger = 4) = (configuration_changes IS NOT NULL)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_screen_time_captures (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    observation_start_at timestamptz NOT NULL CHECK (isfinite(observation_start_at)),
    observation_end_at timestamptz NOT NULL CHECK (isfinite(observation_end_at)),
    first_pickup_at timestamptz CHECK (isfinite(first_pickup_at)),
    longest_activity_start_at timestamptz CHECK (isfinite(longest_activity_start_at)),
    longest_activity_end_at timestamptz CHECK (isfinite(longest_activity_end_at)),
    screen_time_updated_at timestamptz CHECK (isfinite(screen_time_updated_at)),
    capture_sequence_generation uuid,
    capture_sequence bigint,
    capture_order bigint GENERATED ALWAYS AS IDENTITY,
    -- Selection rows (row kind 5): the instant the participant's choice of apps, categories and websites changed.
    selection_changed_at timestamptz CHECK (isfinite(selection_changed_at)),
    CHECK ((capture_sequence_generation IS NULL AND capture_sequence IS NULL)
        OR (capture_sequence_generation IS NOT NULL AND capture_sequence IS NOT NULL AND capture_sequence > 0)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    screen_time_item_id integer NOT NULL,
    observation_start_offset_seconds integer NOT NULL CHECK (observation_start_offset_seconds BETWEEN -64800 AND 64800),
    observation_end_offset_seconds integer NOT NULL CHECK (observation_end_offset_seconds BETWEEN -64800 AND 64800),
    duration_seconds integer NOT NULL,
    notification_count integer,
    pickup_count integer,
    first_pickup_offset_seconds integer CHECK (first_pickup_offset_seconds BETWEEN -64800 AND 64800),
    longest_activity_start_offset_seconds integer CHECK (longest_activity_start_offset_seconds BETWEEN -64800 AND 64800),
    longest_activity_end_offset_seconds integer CHECK (longest_activity_end_offset_seconds BETWEEN -64800 AND 64800),
    pickups_without_app_count integer CHECK (pickups_without_app_count >= 0),
    screen_time_updated_offset_seconds integer CHECK (screen_time_updated_offset_seconds BETWEEN -64800 AND 64800),
    -- Selection rows (row kind 5): how many apps, categories and websites the participant chose for reading.
    selected_app_count integer CHECK (selected_app_count >= 0),
    selected_category_count integer CHECK (selected_category_count >= 0),
    selected_web_domain_count integer CHECK (selected_web_domain_count >= 0),
    selection_changed_offset_seconds integer CHECK (selection_changed_offset_seconds BETWEEN -64800 AND 64800),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    observation_start_ns smallint NOT NULL CHECK (observation_start_ns BETWEEN 0 AND 999),
    observation_end_ns smallint NOT NULL CHECK (observation_end_ns BETWEEN 0 AND 999),
    first_pickup_ns smallint CHECK (first_pickup_ns BETWEEN 0 AND 999),
    longest_activity_start_ns smallint CHECK (longest_activity_start_ns BETWEEN 0 AND 999),
    longest_activity_end_ns smallint CHECK (longest_activity_end_ns BETWEEN 0 AND 999),
    screen_time_updated_ns smallint CHECK (screen_time_updated_ns BETWEEN 0 AND 999),
    selection_changed_ns smallint CHECK (selection_changed_ns BETWEEN 0 AND 999),
    CHECK (num_nonnulls(selected_app_count, selected_category_count, selected_web_domain_count,
        selection_changed_at, selection_changed_ns, selection_changed_offset_seconds) IN (0, 6)),
    CHECK (num_nonnulls(first_pickup_at, first_pickup_offset_seconds, first_pickup_ns) IN (0, 3)),
    CHECK (num_nonnulls(longest_activity_start_at, longest_activity_start_offset_seconds, longest_activity_start_ns) IN (0, 3)),
    CHECK (num_nonnulls(longest_activity_end_at, longest_activity_end_offset_seconds, longest_activity_end_ns) IN (0, 3)),
    CHECK (num_nonnulls(screen_time_updated_at, screen_time_updated_offset_seconds, screen_time_updated_ns) IN (0, 3)),
    device_model text,
    FOREIGN KEY (stream_id, screen_time_item_id) REFERENCES public.screen_time_items,
    CHECK ((observation_start_at, observation_start_ns) <= (observation_end_at, observation_end_ns)),
    CHECK ((longest_activity_start_at IS NULL) = (longest_activity_end_at IS NULL)),
    CHECK ((longest_activity_start_at, longest_activity_start_ns) < (longest_activity_end_at, longest_activity_end_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);
CREATE INDEX ON public.ios_screen_time_captures (stream_id, observation_start_at);
-- A pre-sequence retry can carry a different client UUID. Match the V6 content key.
CREATE UNIQUE INDEX ios_screen_time_legacy_capture ON public.ios_screen_time_captures
    (stream_id, screen_time_item_id, observation_start_at, observation_start_ns,
     observation_end_at, observation_end_ns, recorded_at, recorded_ns,
     zone_id, duration_seconds, notification_count, pickup_count)
    NULLS NOT DISTINCT WHERE capture_sequence_generation IS NULL;

CREATE TABLE public.ios_screen_state_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    kind smallint NOT NULL,
    state smallint NOT NULL,
    observed_by text,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_motion_activities (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    activity_start_at timestamptz NOT NULL CHECK (isfinite(activity_start_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    activity_start_offset_seconds integer NOT NULL CHECK (activity_start_offset_seconds BETWEEN -64800 AND 64800),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    activity_start_ns smallint NOT NULL CHECK (activity_start_ns BETWEEN 0 AND 999),
    confidence smallint NOT NULL,
    is_stationary boolean NOT NULL,
    is_walking boolean NOT NULL,
    is_running boolean NOT NULL,
    is_automotive boolean NOT NULL,
    is_cycling boolean NOT NULL,
    is_unknown boolean NOT NULL,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_pedometer_bins (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    bin_start_at timestamptz NOT NULL CHECK (isfinite(bin_start_at)),
    bin_end_at timestamptz NOT NULL CHECK (isfinite(bin_end_at)),
    steps bigint NOT NULL,
    distance_meters double precision,
    average_active_pace_seconds_per_meter double precision,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    bin_start_offset_seconds integer NOT NULL CHECK (bin_start_offset_seconds BETWEEN -64800 AND 64800),
    bin_end_offset_seconds integer NOT NULL CHECK (bin_end_offset_seconds BETWEEN -64800 AND 64800),
    floors_ascended integer,
    floors_descended integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    bin_start_ns smallint NOT NULL CHECK (bin_start_ns BETWEEN 0 AND 999),
    bin_end_ns smallint NOT NULL CHECK (bin_end_ns BETWEEN 0 AND 999),
    CHECK ((bin_start_at, bin_start_ns) <= (bin_end_at, bin_end_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_battery_readings (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    level double precision CHECK (level BETWEEN 0 AND 1),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    state smallint NOT NULL,
    is_low_power_mode boolean,
    observed_by text,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_network_path_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    status smallint NOT NULL,
    is_expensive boolean NOT NULL,
    is_constrained boolean NOT NULL,
    interfaces smallint[] NOT NULL,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_sound_classifications (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    window_start_at timestamptz NOT NULL CHECK (isfinite(window_start_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    window_start_offset_seconds integer NOT NULL CHECK (window_start_offset_seconds BETWEEN -64800 AND 64800),
    window_seconds integer NOT NULL CHECK (window_seconds > 0),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    window_start_ns smallint NOT NULL CHECK (window_start_ns BETWEEN 0 AND 999),
    labels jsonb NOT NULL CHECK (jsonb_typeof(labels) = 'array'),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.ios_user_identifications (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    prompted_at timestamptz NOT NULL CHECK (isfinite(prompted_at)),
    answered_at timestamptz CHECK (isfinite(answered_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    prompted_offset_seconds integer NOT NULL CHECK (prompted_offset_seconds BETWEEN -64800 AND 64800),
    answered_offset_seconds integer CHECK (answered_offset_seconds BETWEEN -64800 AND 64800),
    threshold_minutes integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    prompted_ns smallint NOT NULL CHECK (prompted_ns BETWEEN 0 AND 999),
    answered_ns smallint CHECK (answered_ns BETWEEN 0 AND 999),
    prompt_trigger smallint NOT NULL,
    -- The Shared Device Use answer string; empty exactly when the prompt went unanswered.
    answer text CHECK (answer IN ('Study Participant', 'Someone Else')),
    CHECK (num_nonnulls(answered_at, answered_offset_seconds, answered_ns) IN (0, 3)),
    CHECK ((answer IS NULL) = (answered_at IS NULL)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

CREATE TABLE public.upload_diagnostics (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    first_occurred_at timestamptz NOT NULL CHECK (isfinite(first_occurred_at)),
    last_occurred_at timestamptz NOT NULL CHECK (isfinite(last_occurred_at)),
    -- Detail fields, each set exactly on its issue code (Android and iPhone Chronicle Diagnostics), sit with the
    -- columns of their width.
    read_window_start_at timestamptz CHECK (isfinite(read_window_start_at)),
    read_window_end_at timestamptz CHECK (isfinite(read_window_end_at)),
    clock_shift_seconds bigint,
    build_id integer NOT NULL REFERENCES public.builds,
    diagnostic_day date NOT NULL CHECK (isfinite(diagnostic_day)),
    occurrence_count integer NOT NULL CHECK (occurrence_count > 0),
    rows_returned integer CHECK (rows_returned >= 0),
    standby_bucket integer,
    hours_read integer CHECK (hours_read >= 0),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    module_family smallint NOT NULL,
    issue_code smallint NOT NULL,
    first_occurred_ns smallint NOT NULL CHECK (first_occurred_ns BETWEEN 0 AND 999),
    last_occurred_ns smallint NOT NULL CHECK (last_occurred_ns BETWEEN 0 AND 999),
    http_status smallint CHECK (http_status BETWEEN 100 AND 599),
    capture_hold_reason smallint,
    read_window_start_ns smallint CHECK (read_window_start_ns BETWEEN 0 AND 999),
    read_window_end_ns smallint CHECK (read_window_end_ns BETWEEN 0 AND 999),
    prompt_outcome smallint,
    read_outcome smallint,
    read_trigger smallint,
    is_background_restricted boolean,
    is_enabled boolean,
    error_type text,
    exit_reason text,
    version_before text,
    version_after text,
    prompt_id text,
    time_zone_before text,
    time_zone_after text,
    CHECK (num_nonnulls(read_window_start_at, read_window_start_ns) IN (0, 2)),
    CHECK (num_nonnulls(read_window_end_at, read_window_end_ns) IN (0, 2)),
    CHECK ((first_occurred_at, first_occurred_ns) <= (last_occurred_at, last_occurred_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', first_occurred_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

-- Releases travel on the diagnostics stream, which carries no zone. A restore
-- writes the verdict separately from the immutable, phone-supplied fields.
CREATE TABLE public.release_spans (
    released_at timestamptz NOT NULL CHECK (isfinite(released_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    first_captured_at timestamptz NOT NULL CHECK (isfinite(first_captured_at)),
    last_captured_at timestamptz NOT NULL CHECK (isfinite(last_captured_at)),
    accept_mark pg_lsn NOT NULL,
    accept_system_identifier bigint NOT NULL,
    covered_through_at_release pg_lsn,
    verdict_restore_op uuid,
    build_id integer NOT NULL REFERENCES public.builds,
    row_count integer NOT NULL CHECK (row_count > 0),
    accept_timeline integer NOT NULL CHECK (accept_timeline > 0),
    released_ns smallint NOT NULL CHECK (released_ns BETWEEN 0 AND 999),
    first_captured_ns smallint NOT NULL CHECK (first_captured_ns BETWEEN 0 AND 999),
    last_captured_ns smallint NOT NULL CHECK (last_captured_ns BETWEEN 0 AND 999),
    source_id smallint NOT NULL REFERENCES public.sources,
    verdict smallint CHECK (verdict IN (1, 2)),
    CHECK ((verdict IS NULL) = (verdict_restore_op IS NULL)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', released_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

-- Separated data types (work order 19 Dec 2026): System Events, In-App Sections, Shared Device Use and
-- Notifications each have their own upload and table. Usage-log rows keep their usage identity; the
-- captured zone name is interned like every other record.
CREATE TABLE public.android_system_events (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    clock_shift_millis bigint,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    event_type integer NOT NULL CHECK (event_type IN (15, 16, 17, 18, 26, 27, 28, 29)
        OR event_type IN (65584, 65600, 65601, 65602, 65603, 65616, 65632, 65633, 65648)),
    android_sdk integer,
    memory_trim_level integer,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    zone_provenance smallint,
    usage_identity_version smallint CHECK (usage_identity_version = 2),
    is_uncertain_reread boolean,
    app_package_name text NOT NULL,
    interaction_type text NOT NULL,
    android_version text,
    android_build text,
    security_patch text,
    previous_android_version text,
    -- Usage-log rows (types below 0x10000) carry their usage identity; Chronicle's own rows do not.
    CHECK ((event_type < 65536) = (usage_identity_version IS NOT NULL AND is_uncertain_reread IS NOT NULL)),
    CHECK (num_nonnulls(android_version, android_sdk, android_build, security_patch, previous_android_version) = 0
        OR event_type = 65648),
    CHECK (clock_shift_millis IS NULL OR event_type = 65616),
    CHECK (memory_trim_level IS NULL OR event_type = 65584),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

-- One row per App Usage activity row (types 1, 2, 23) while In-App Sections is on: only the section's name.
-- The client ID is the App Usage row's clientEventId, so the combined file joins on it.
CREATE TABLE public.android_in_app_sections (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL CHECK (event_type IN (1, 2, 23)),
    app_package_name text NOT NULL,
    activity_class text NOT NULL CHECK (activity_class <> '' AND length(activity_class) <= 1024),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

-- One answered Shared Device Use prompt and the span of usage it labels. recorded_at is the answer.
CREATE TABLE public.android_shared_device_use (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    prompted_at timestamptz NOT NULL CHECK (isfinite(prompted_at)),
    applies_from_at timestamptz NOT NULL CHECK (isfinite(applies_from_at)),
    applies_until_at timestamptz NOT NULL CHECK (isfinite(applies_until_at)),
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    prompted_offset_seconds integer NOT NULL CHECK (prompted_offset_seconds BETWEEN -64800 AND 64800),
    applies_from_offset_seconds integer NOT NULL CHECK (applies_from_offset_seconds BETWEEN -64800 AND 64800),
    applies_until_offset_seconds integer NOT NULL CHECK (applies_until_offset_seconds BETWEEN -64800 AND 64800),
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    prompted_ns smallint NOT NULL CHECK (prompted_ns BETWEEN 0 AND 999),
    applies_from_ns smallint NOT NULL CHECK (applies_from_ns BETWEEN 0 AND 999),
    applies_until_ns smallint NOT NULL CHECK (applies_until_ns BETWEEN 0 AND 999),
    answer text NOT NULL CHECK (answer IN ('Study Participant', 'Someone Else')),
    CHECK ((prompted_at, prompted_ns) <= (recorded_at, recorded_ns)),
    CHECK ((recorded_at, recorded_ns) <= (applies_from_at, applies_from_ns)),
    CHECK ((applies_from_at, applies_from_ns) < (applies_until_at, applies_until_ns)),
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', prompted_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

-- Usage-log types 10 (Notification Seen) and 12 (Notification Interruption): package and time only.
CREATE TABLE public.android_notifications (
    recorded_at timestamptz NOT NULL CHECK (isfinite(recorded_at)),
    upload_id bigint NOT NULL,
    record_id uuid NOT NULL,
    stream_id bigint NOT NULL REFERENCES public.streams,
    zone_id integer NOT NULL REFERENCES public.time_zones,
    offset_seconds integer NOT NULL CHECK (offset_seconds BETWEEN -64800 AND 64800),
    build_id integer NOT NULL REFERENCES public.builds,
    recorded_ns smallint NOT NULL CHECK (recorded_ns BETWEEN 0 AND 999),
    event_type smallint NOT NULL CHECK (event_type IN (10, 12)),
    zone_provenance smallint,
    usage_identity_version smallint NOT NULL CHECK (usage_identity_version = 2),
    is_uncertain_reread boolean NOT NULL,
    app_package_name text NOT NULL,
    application_label text NOT NULL,
    interaction_type text NOT NULL,
    PRIMARY KEY (stream_id, record_id),
    CHECK ((uuid_extract_version(record_id) = 7 AND
            uuid_extract_timestamp(record_id) = greatest(timestamptz '1970-01-01 00:00:00+00',
                                                         date_trunc('milliseconds', recorded_at))) IS TRUE)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);

-- Scope each record to a visible stream of its own source. Repeatable source
-- seeds run after versioned migrations, so resolve source names at query time.
DO $$
DECLARE
    relation_name text;
    source_name text;
    field_name text;
BEGIN
    FOR relation_name, source_name IN VALUES
        ('android_battery_readings', 'android_battery'),
        ('android_interaction_events', 'android_accessibility_interaction'),
        ('android_audio_events', 'android_audio_activity'),
        ('android_audio_content_events', 'android_audio_content'),
        ('android_notification_events', 'android_notification_activity'),
        ('android_sleep_events', 'android_sleep_segments'),
        ('android_activity_recognition_events', 'android_activity_recognition'),
        ('android_health_metrics', 'android_health_connect'),
        ('android_connectivity_events', 'android_connectivity'),
        ('android_network_usage_buckets', 'android_app_network_usage'),
        ('android_settings_snapshots', 'android_device_settings'),
        ('android_system_events', 'android_device_lifecycle'),
        ('android_in_app_sections', 'android_usage_events_activity_class'),
        ('android_shared_device_use', 'android_user_identification'),
        ('android_notifications', 'android_notifications'),
        ('ios_screen_time_captures', 'ios_screen_time'),
        ('ios_screen_state_events', 'ios_screen_state'),
        ('ios_motion_activities', 'ios_motion_activity'),
        ('ios_pedometer_bins', 'ios_pedometer'),
        ('ios_battery_readings', 'ios_battery'),
        ('ios_network_path_events', 'ios_network_path'),
        ('ios_sound_classifications', 'ios_sound_classification'),
        ('ios_user_identifications', 'ios_user_identification'),
        ('upload_diagnostics', 'android_upload_diagnostics'),
        ('screen_time_items', 'ios_screen_time'),
        ('release_spans', 'android_upload_diagnostics')
    LOOP
        EXECUTE format('ALTER TABLE public.%I ENABLE ROW LEVEL SECURITY', relation_name);
        EXECUTE format('ALTER TABLE public.%I FORCE ROW LEVEL SECURITY', relation_name);
        EXECUTE format('CREATE POLICY visible_records ON public.%I USING (
            stream_id IN (
                SELECT stream_id FROM public.streams JOIN public.sources USING (source_id)
                WHERE name = ANY (%L::text[])
            )
        )', relation_name, CASE WHEN source_name = 'android_upload_diagnostics'
            THEN ARRAY[source_name, 'ios_chronicle_diagnostics'] ELSE ARRAY[source_name] END);
        EXECUTE format('GRANT SELECT, INSERT ON public.%I TO chronicle_app', relation_name);
        -- Keep captured text and structured content out of column statistics.
        FOR field_name IN
            SELECT attname FROM pg_attribute
            WHERE attrelid = format('public.%I', relation_name)::regclass AND attnum > 0 AND attlen = -1
        LOOP
            EXECUTE format('ALTER TABLE public.%I ALTER COLUMN %I SET STATISTICS 0', relation_name, field_name);
        END LOOP;
    END LOOP;
END
$$;

CREATE POLICY phone_release ON public.release_spans AS RESTRICTIVE FOR INSERT TO chronicle_app
    WITH CHECK (verdict IS NULL AND verdict_restore_op IS NULL);

CREATE TABLE public.upload_loss_counts (
    loss_count bigint NOT NULL CHECK (loss_count >= 0),
    counter_sequence bigint NOT NULL CHECK (counter_sequence >= 0),
    device_id integer NOT NULL REFERENCES public.devices (device_id),
    count_day date NOT NULL CHECK (isfinite(count_day)),
    source_id smallint NOT NULL REFERENCES public.sources,
    reason smallint NOT NULL CHECK (reason > 0),
    PRIMARY KEY (device_id, count_day, source_id, reason)
) USING tde_heap WITH (fillfactor=100, autovacuum_vacuum_insert_scale_factor=0.02,
    toast.autovacuum_vacuum_insert_scale_factor=0.02, autovacuum_vacuum_scale_factor=0.05);
ALTER TABLE public.upload_loss_counts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.upload_loss_counts FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_counts ON public.upload_loss_counts USING (
    device_id IN (SELECT device_id FROM public.devices)
);
GRANT SELECT, INSERT, UPDATE (loss_count, counter_sequence) ON public.upload_loss_counts TO chronicle_app;
