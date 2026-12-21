-- Sensor bursts already maintain stream_status in V6. For other research streams use
-- actual inserted rows, never an upload attempt, diagnostics, a receipt or a duplicate.
-- Android snapshots travel with usage events. Track their owners separately so that
-- a battery heartbeat can neither clear a Device State alert nor mask silent app usage.
ALTER TABLE public.stream_status ADD COLUMN last_usage_at timestamptz,
                                 ADD COLUMN last_lifecycle_at timestamptz,
                                 ADD COLUMN last_battery_at timestamptz,
                                 ADD COLUMN last_connectivity_at timestamptz,
                                 ADD COLUMN last_device_settings_at timestamptz;
CREATE FUNCTION public.chronicle_record_status() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    affected bigint[];
    fields text := 'stream_id, upload_id, recorded_at, offset_seconds, ' || CASE WHEN TG_TABLE_NAME = 'android_usage_events'
        THEN 'public.chronicle_usage_source(app_package_name, event_type)' ELSE 'NULL::text' END || ' AS owner_name';
    records text := 'SELECT ' || fields || ' FROM arrivals';
BEGIN
    IF TG_OP = 'DELETE' THEN
        affected := ARRAY(SELECT DISTINCT stream_id FROM departures);
        IF cardinality(affected) = 0 THEN RETURN NULL; END IF;
        DELETE FROM public.stream_status WHERE stream_id = ANY(affected);
        DELETE FROM public.stream_days WHERE stream_id = ANY(affected);
        records := format('SELECT %s FROM public.%I WHERE stream_id = ANY($1)', fields,
                          TG_TABLE_NAME);
    END IF;
    EXECUTE format($query$
        WITH batch AS (
            SELECT r.*, u.received_at, max(u.received_at) OVER (PARTITION BY r.stream_id) AS newest,
                   ((r.recorded_at AT TIME ZONE 'UTC') + make_interval(secs => r.offset_seconds))::date AS local_day
            FROM (%s) r JOIN public.uploads u USING (upload_id)
        ), status AS (
        INSERT INTO public.stream_status AS s
        SELECT stream_id, min(received_at), max(received_at), min(recorded_at), max(recorded_at),
               count(*), max(upload_id) FILTER (WHERE received_at = newest),
               max(received_at) FILTER (WHERE owner_name = 'android_usage_events'),
               max(received_at) FILTER (WHERE owner_name = 'android_device_lifecycle'),
               max(received_at) FILTER (WHERE owner_name = 'android_battery'),
               max(received_at) FILTER (WHERE owner_name = 'android_connectivity'),
               max(received_at) FILTER (WHERE owner_name = 'android_device_settings')
        FROM batch GROUP BY stream_id ORDER BY stream_id
        ON CONFLICT (stream_id) DO UPDATE SET
            first_stored_at = least(s.first_stored_at, excluded.first_stored_at),
            last_stored_at = greatest(s.last_stored_at, excluded.last_stored_at),
            first_recorded_at = least(s.first_recorded_at, excluded.first_recorded_at),
            last_recorded_at = greatest(s.last_recorded_at, excluded.last_recorded_at),
            last_usage_at = greatest(s.last_usage_at, excluded.last_usage_at),
            last_lifecycle_at = greatest(s.last_lifecycle_at, excluded.last_lifecycle_at),
            last_battery_at = greatest(s.last_battery_at, excluded.last_battery_at),
            last_connectivity_at = greatest(s.last_connectivity_at, excluded.last_connectivity_at),
            last_device_settings_at = greatest(s.last_device_settings_at, excluded.last_device_settings_at),
            records_total = s.records_total + excluded.records_total,
            last_upload_id = CASE WHEN (excluded.last_stored_at, excluded.last_upload_id)
                                     > (s.last_stored_at, s.last_upload_id)
                                  THEN excluded.last_upload_id ELSE s.last_upload_id END
        ), dated AS (
            SELECT stream_id,local_day,recorded_at,received_at,
                   lag(recorded_at) OVER (PARTITION BY stream_id,local_day ORDER BY recorded_at) AS previous
            FROM batch
        )
        INSERT INTO public.stream_days AS d
        SELECT stream_id,min(recorded_at),max(recorded_at),count(*),0,0,0,
               count(*) FILTER (WHERE recorded_at > received_at + interval '10 minutes'),
               0,local_day,greatest(0,floor(extract(epoch FROM max(recorded_at - previous)))::integer),
               greatest(0,extract(epoch FROM max(recorded_at-received_at))), max(received_at)
        FROM dated GROUP BY stream_id,local_day ORDER BY stream_id,local_day
        ON CONFLICT (stream_id,local_day) DO UPDATE SET
            first_recorded_at = least(d.first_recorded_at, excluded.first_recorded_at),
            last_recorded_at = greatest(d.last_recorded_at, excluded.last_recorded_at),
            record_count = d.record_count + excluded.record_count,
            future_dated_count = d.future_dated_count + excluded.future_dated_count,
            last_report_at = greatest(d.last_report_at, excluded.last_report_at),
            max_clock_skew_seconds = greatest(d.max_clock_skew_seconds, excluded.max_clock_skew_seconds),
            max_gap_seconds = CASE WHEN excluded.first_recorded_at < d.last_recorded_at THEN (
                SELECT greatest(0, floor(extract(epoch FROM max(gap)))::integer)
                FROM (
                    SELECT recorded_at-lag(recorded_at) OVER (ORDER BY recorded_at) AS gap
                    FROM public.%I r WHERE r.stream_id=d.stream_id
                      AND ((r.recorded_at AT TIME ZONE 'UTC') + make_interval(secs => r.offset_seconds))::date=d.local_day
                ) ordered
            ) ELSE greatest(d.max_gap_seconds,excluded.max_gap_seconds,
                            floor(extract(epoch FROM excluded.first_recorded_at-d.last_recorded_at))::integer) END
    $query$, records, TG_TABLE_NAME) USING affected;
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_record_status() FROM PUBLIC;
DO $$
DECLARE
    family text;
BEGIN
    FOREACH family IN ARRAY public.chronicle_stream_children() LOOP
        CONTINUE WHEN family IN ('android_sensor_bursts','upload_diagnostics','release_spans','screen_time_items');
        EXECUTE format('CREATE TRIGGER record_status_insert AFTER INSERT ON public.%I
            REFERENCING NEW TABLE AS arrivals FOR EACH STATEMENT
            EXECUTE FUNCTION public.chronicle_record_status()', family);
        EXECUTE format('CREATE TRIGGER record_status_delete AFTER DELETE ON public.%I
            REFERENCING OLD TABLE AS departures FOR EACH STATEMENT
            EXECUTE FUNCTION public.chronicle_record_status()', family);
    END LOOP;
END $$;

-- Both the alert refresh and the participant page read the same logical sources.
-- A source may have arrivals in its native stream and in the shared usage stream.
CREATE VIEW public.chronicle_source_activity WITH (security_invoker=true) AS
SELECT s.study_id, s.participant_id, s.device_id, value.source_id, value.last_stored_at
FROM public.streams s JOIN public.stream_status st USING (stream_id)
CROSS JOIN LATERAL (VALUES
    (s.source_id, CASE WHEN s.source_id=1 THEN st.last_usage_at ELSE st.last_stored_at END),
    (3::smallint, st.last_lifecycle_at),
    (8::smallint, st.last_battery_at),
    (28::smallint, st.last_connectivity_at),
    (30::smallint, st.last_device_settings_at)
) AS value(source_id, last_stored_at)
WHERE value.last_stored_at IS NOT NULL;
GRANT SELECT ON public.chronicle_source_activity TO chronicle_app;

-- Retain the arrival time independently of the capture date. A late phone
-- upload can report an old day. Unchanged retries must not renew a loss.
ALTER TABLE public.upload_loss_counts ADD COLUMN last_report_at timestamptz NOT NULL DEFAULT now();
CREATE FUNCTION public.chronicle_refresh_report_time() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    NEW.last_report_at := now();
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_refresh_report_time() FROM PUBLIC;
CREATE TRIGGER receipt_date BEFORE UPDATE ON public.upload_loss_counts
    FOR EACH ROW WHEN (NEW.loss_count IS DISTINCT FROM OLD.loss_count)
    EXECUTE FUNCTION public.chronicle_refresh_report_time();

CREATE TABLE public.participant_alerts (
    alert_id uuid DEFAULT uuidv7() PRIMARY KEY,
    study_id uuid NOT NULL,
    participant_id text NOT NULL,
    kind text NOT NULL,
    source_id smallint REFERENCES public.sources,
    first_seen_at timestamptz NOT NULL,
    last_seen_at timestamptz NOT NULL,
    cleared_at timestamptz,
    acknowledged_at timestamptz,
    acknowledged_by text,
    details jsonb NOT NULL,
    CHECK ((acknowledged_at IS NULL) = (acknowledged_by IS NULL)),
    FOREIGN KEY (study_id,participant_id) REFERENCES public.study_participants ON DELETE CASCADE
) USING tde_heap;
CREATE UNIQUE INDEX participant_alerts_open ON public.participant_alerts
    (study_id, participant_id, kind, source_id) NULLS NOT DISTINCT WHERE cleared_at IS NULL;
CREATE INDEX participant_alerts_owner ON public.participant_alerts(study_id,participant_id);
ALTER TABLE public.participant_alerts ALTER COLUMN participant_id SET STATISTICS 0;
ALTER TABLE public.participant_alerts ALTER COLUMN acknowledged_by SET STATISTICS 0;
ALTER TABLE public.participant_alerts ALTER COLUMN details SET STATISTICS 0;
ALTER TABLE public.participant_alerts ENABLE ROW LEVEL SECURITY;
ALTER TABLE public.participant_alerts FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_alerts ON public.participant_alerts FOR SELECT USING (
    (study_id,participant_id) IN (SELECT study_id,participant_id FROM public.study_participants
                                WHERE participation_status = 'ENROLLED' AND processing_blocked_at IS NULL)
);
REVOKE ALL ON public.participant_alerts FROM PUBLIC, chronicle_app;
GRANT SELECT ON public.participant_alerts TO chronicle_app;

-- The standalone storage-only fixture has no authentication tables.
DO $$
BEGIN
    IF to_regclass('public.api_keys') IS NOT NULL THEN
        CREATE VIEW public.participant_activity WITH (security_invoker=true) AS
        SELECT p.study_id, p.participant_id,
               (SELECT max(st.last_stored_at)
                FROM public.streams s JOIN public.stream_status st USING (stream_id)
                WHERE (s.study_id, s.participant_id) = (p.study_id, p.participant_id)) AS last_data_at,
               (SELECT max(k.last_used_at) FROM public.api_keys k
                WHERE (k.study_id, k.participant_id) = (p.study_id, p.participant_id)
                  AND k.random_device_id IS NOT NULL) AS last_contact_at
        FROM public.study_participants p WHERE p.processing_blocked_at IS NULL;
        GRANT SELECT ON public.participant_activity TO chronicle_app;

        -- Reapply enrollment/withdrawal checks when dispatching a notification,
        -- including changes since the most recent hourly refresh.
        CREATE VIEW public.chronicle_alert_eligible WITH (security_invoker=true) AS
            SELECT p.study_id, p.participant_id, p.updated_at,
                   p.closed_capture_windows + s.closed_capture_windows AS closed,
                   (SELECT c.cutoff_at FROM public.participant_purge_cutoffs c
                    WHERE c.study_id=p.study_id AND c.participant_block_token=
                      public.chronicle_participant_block_token(p.study_id,p.participant_id)) AS purge_cutoff
            FROM public.study_participants p JOIN public.studies s USING (study_id)
            LEFT JOIN public.study_limits l USING (study_id)
            WHERE p.participation_status = 'ENROLLED'
              AND p.processing_blocked_at IS NULL AND s.lifecycle_status = 'ACTIVE'
              AND (l.study_ends_at IS NULL OR l.study_ends_at > now())
              AND NOT public.chronicle_has_participant_erasure(p.study_id,p.participant_id)
              AND NOT EXISTS (SELECT FROM public.data_deletion_operations op WHERE op.study_id=p.study_id
                  AND op.participant_id=p.participant_id AND op.mode='COLLECTED_DATA_PURGE'
                  AND op.status IN ('ERASING','VERIFYING','FAILED'))
              AND NOT EXISTS (SELECT FROM public.mobile_withdrawal_requests w
                              WHERE (w.study_id,w.participant_id)=(p.study_id,p.participant_id));
        CREATE VIEW public.chronicle_notifiable_alerts WITH (security_invoker=true) AS
        SELECT a.study_id, a.participant_id, a.alert_id, a.first_seen_at, a.kind
        FROM public.participant_alerts a JOIN public.chronicle_alert_eligible USING (study_id,participant_id)
        WHERE a.cleared_at IS NULL AND a.acknowledged_at IS NULL
          AND a.kind IN ('NO_DATA','NOT_ENROLLED');
        GRANT SELECT ON public.chronicle_alert_eligible,public.chronicle_notifiable_alerts TO chronicle_app;
    END IF;
END $$;

-- Refresh one study at a time. Window values come from that study's enabled source
-- policies, in seconds, with the configured cadence floor already applied.
CREATE FUNCTION public.chronicle_refresh_alerts(p_study uuid, p_windows jsonb) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT public.chronicle_rls_is_admin() THEN
        RAISE insufficient_privilege USING MESSAGE = 'Alert refresh requires the system context';
    END IF;
    IF jsonb_typeof(p_windows) IS DISTINCT FROM 'object'
       OR (p_windows->>'volume_percent')::int NOT BETWEEN 1 AND 100
       OR (p_windows->>'gap_factor')::int NOT BETWEEN 1 AND 100
       OR (p_windows->>'clock_skew_seconds')::int NOT BETWEEN 1 AND 86400
       OR EXISTS (
        SELECT FROM jsonb_each(p_windows) w WHERE jsonb_typeof(w.value) <> 'number' OR w.value::bigint < 0
    ) THEN
        RAISE invalid_parameter_value USING MESSAGE = 'Expected a source window in seconds';
    END IF;
    PERFORM pg_advisory_xact_lock(hashtextextended('chronicle-alerts:' || p_study::text, 0));
    PERFORM FROM public.study_participants WHERE study_id = p_study ORDER BY participant_id FOR SHARE;
    MERGE INTO public.participant_alerts a
    USING (
        WITH enrolled AS (
            SELECT * FROM public.chronicle_alert_eligible WHERE study_id=p_study
        ), history AS (
            SELECT p.participant_id, d.device_id, d.activated_at, p.closed, p.purge_cutoff,
                   h.platform, h.received_at,
                   h.acknowledged_modules, h.declined_modules, h.unavailable_modules, h.decision_seq, h.settings_version,
                   max(h.decision_seq) OVER (PARTITION BY d.device_id) AS latest,
                   row_number() OVER (PARTITION BY d.device_id ORDER BY h.decision_seq DESC) AS ordinal
            FROM enrolled p JOIN public.devices d USING (study_id,participant_id)
            JOIN public.api_keys k USING (study_id,participant_id,random_device_id)
            JOIN public.participant_collection_acknowledgment h
              ON (h.study_id,h.participant_id,h.evidence_api_key_id)=(k.study_id,k.participant_id,k.key_id)
            WHERE d.activated_at IS NOT NULL AND NOT k.is_revoked AND k.expires_at > now()
              AND lower(d.device_type) = h.platform
        ), current_history AS (
            -- Only explicit choices after the last missing sequence are reliable.
            SELECT * FROM history WHERE latest - decision_seq = ordinal - 1
        ), choices AS (
            SELECT DISTINCT ON (h.device_id,m.name)
                   h.device_id,m.name,h.settings_version,h.received_at,h.declined_modules ? m.name AS declined,
                   h.acknowledged_modules ? m.name AND NOT h.declined_modules ? m.name
                     AND NOT h.unavailable_modules ? m.name AS accepted
            FROM current_history h CROSS JOIN LATERAL jsonb_array_elements_text(
                h.acknowledged_modules || h.declined_modules || h.unavailable_modules) m(name)
            ORDER BY h.device_id,m.name,h.decision_seq DESC
        ), halted AS (
            -- Required consent can halt the whole device even for non-stream
            -- policies (optional columns are not independent research streams).
            SELECT h.device_id FROM (
                SELECT device_id,platform,min(decision_seq)>1 AS has_gap
                FROM current_history GROUP BY device_id,platform
            ) h CROSS JOIN LATERAL jsonb_object_keys(p_windows) w(key)
            LEFT JOIN choices c ON c.device_id=h.device_id AND c.name=substr(w.key,10)
            WHERE starts_with(w.key,'required_' || h.platform || '_') AND p_windows->>w.key='1'
              AND ((h.has_gap AND c.name IS NULL)
                OR (c.declined AND (c.settings_version BETWEEN
                    (p_windows->>'first_contiguous_version')::int AND
                    (p_windows->>('epoch_'||c.name))::int - 1) IS NOT TRUE))
        ), decisions AS (
            -- The caller projects the locked immutable ledger using the same
            -- withConsentEpochs rules as upload authorization. Gaps, unissued
            -- versions and disable/re-enable cycles invalidate old acceptances.
            SELECT h.participant_id,h.device_id,h.closed,source.source_id,source.name,source.is_sensor,
                   greatest(h.activated_at,h.purge_cutoff,c.received_at) AS active_from,
                   to_timestamp((p_windows->>('policy_since_'||source.name))::bigint) AS policy_since,
                   (p_windows->>source.name)::bigint AS seconds
            FROM current_history h JOIN choices c USING (device_id)
            JOIN public.sources source ON source.name=c.name AND source.is_active AND p_windows ? source.name
                AND split_part(source.name,'_',1) = h.platform
                AND source.name NOT IN ('android_upload_diagnostics','android_sensor_availability','ios_chronicle_diagnostics')
            WHERE h.ordinal=1 AND c.accepted AND c.settings_version>0
              AND c.settings_version BETWEEN (p_windows->>('epoch_'||source.name))::int
                                         AND (p_windows->>'settings_version')::int
              AND NOT EXISTS (SELECT FROM halted WHERE halted.device_id=h.device_id)
        ), missing AS (
            SELECT d.participant_id, d.source_id, d.seconds, timing.last_stored_at,
                   -- Count only open seconds, even across overlapping study and participant pauses.
                   greatest(timing.last_stored_at,d.active_from,app.active_from) AS since,d.closed
            FROM decisions d
            LEFT JOIN decisions app ON d.name='android_device_lifecycle'
                AND app.device_id=d.device_id AND app.name='android_usage_events'
            CROSS JOIN LATERAL (
                SELECT max(st.last_stored_at) AS last_stored_at
                FROM public.chronicle_source_activity st
                WHERE st.device_id=d.device_id AND st.source_id=d.source_id
            ) timing
            -- Without App Usage, Device State can only report low memory, which may never occur.
            WHERE d.name<>'android_device_lifecycle' OR app.device_id IS NOT NULL
        ), daily AS (
            -- Inspect recent arrivals by receipt, including backlogged days.
            -- Also synthesize a zero when a fully elapsed scheduled day has no
            -- rows (even when the source has never created a stream).
            SELECT e.participant_id,e.source_id,d.local_day,d.non_finite_count,d.constant_burst_count,
                   d.max_gap_seconds,d.max_clock_skew_seconds,
                   coalesce(CASE WHEN e.is_sensor THEN d.burst_count ELSE d.record_count END,0) AS actual,
                   (p_windows->>('expected_'||e.name))::bigint AS expected,
                   (p_windows->>('cadence_'||e.name))::bigint AS cadence,
                   coalesce((p_windows->>'volume_percent')::int,50) AS volume_percent,
                   coalesce((p_windows->>'gap_factor')::int,3) AS gap_factor,
                   coalesce((p_windows->>'clock_skew_seconds')::int,600) AS skew_limit,
                   -- Only apply a scheduled threshold when it was in force
                   -- throughout the local day, for every supported UTC offset.
                   greatest(e.active_from,e.policy_since)<=bounds.starts AND
                     NOT e.closed && tstzmultirange(tstzrange(bounds.starts,bounds.ends)) AS continuous
            FROM decisions e
            LEFT JOIN public.streams s USING (device_id,source_id)
            CROSS JOIN LATERAL (SELECT (now() AT TIME ZONE 'UTC' - interval '18 hours')::date-1 AS day) complete
            CROSS JOIN LATERAL (
                SELECT sd.local_day,sd.non_finite_count,sd.constant_burst_count,sd.max_gap_seconds,
                       sd.max_clock_skew_seconds,sd.burst_count,sd.record_count
                FROM public.stream_days sd WHERE sd.stream_id=s.stream_id
                  AND (sd.local_day>=complete.day OR sd.last_report_at>=now()-interval '1 day')
                UNION ALL
                SELECT complete.day,NULL,NULL,NULL,NULL,0,0
                WHERE p_windows ? ('expected_'||e.name) AND NOT EXISTS (
                    SELECT FROM public.stream_days sd WHERE sd.stream_id=s.stream_id AND sd.local_day=complete.day)
            ) d CROSS JOIN LATERAL (
                SELECT (d.local_day::timestamp AT TIME ZONE 'UTC') - interval '18 hours' AS starts,
                       (d.local_day::timestamp AT TIME ZONE 'UTC') + interval '42 hours' AS ends
            ) bounds
        ), quality AS (
            SELECT d.participant_id,d.source_id,d.local_day,f.kind,f.observed,f.threshold
            FROM daily d CROSS JOIN LATERAL (VALUES
              ('LOW_VOLUME',d.actual,d.expected::numeric*d.volume_percent/100.0,
                d.local_day < (now() AT TIME ZONE 'UTC' - interval '18 hours')::date AND d.continuous
                AND d.actual*100 < d.expected::numeric*d.volume_percent),
              ('GAP',d.max_gap_seconds,d.cadence::numeric*d.gap_factor,d.continuous AND d.max_gap_seconds > d.cadence::numeric*d.gap_factor),
              ('CLOCK_SKEW',d.max_clock_skew_seconds,d.skew_limit,d.max_clock_skew_seconds > d.skew_limit),
              ('NON_FINITE_VALUES',d.non_finite_count,0,d.non_finite_count > 0),
              ('CONSTANT_VALUES',d.constant_burst_count,0,d.constant_burst_count > 0)
            ) AS f(kind,observed,threshold,fired) WHERE f.fired
        ), counts AS (
            -- Each enrollment publishes cumulative counters. Do not count held rows,
            -- unsettled retries or local rows released before backup as lost.
            SELECT p.participant_id,c.source_id,c.count_day,r.name AS reason,sum(c.loss_count) AS total
            FROM enrolled p JOIN public.devices d USING (study_id,participant_id)
            JOIN public.upload_loss_counts c USING (device_id)
            JOIN public.code_values r ON r.code_list='UploadLossReason' AND r.code=c.reason
            WHERE (c.count_day >= (now() AT TIME ZONE 'UTC')::date - 1
                   OR c.last_report_at>=now()-interval '1 day') AND c.loss_count > 0
              AND r.name IN ('refused','dropped','deleted','expired')
            GROUP BY p.participant_id,c.source_id,c.count_day,r.name
        )
        (SELECT DISTINCT ON (participant_id,source_id) participant_id,source_id,'NO_DATA' AS kind,
               jsonb_build_object('last_stored_at',last_stored_at,'since',since,'window_seconds',seconds) AS details
        FROM missing WHERE since < now() AND extract(epoch FROM now()-since) - coalesce((
            SELECT sum(extract(epoch FROM upper(span)-lower(span)))
            FROM unnest(closed * tstzmultirange(tstzrange(least(since,now()),now(),'[)'))) AS span
        ),0) > seconds
        ORDER BY participant_id,source_id,since,last_stored_at NULLS FIRST)
        UNION ALL
        SELECT p.participant_id,NULL::smallint,'NOT_ENROLLED',
               jsonb_build_object('window_seconds',p_windows->'NOT_ENROLLED')
        FROM enrolled p
        WHERE extract(epoch FROM now()-p.updated_at) > (p_windows->>'NOT_ENROLLED')::bigint
          AND NOT EXISTS (SELECT FROM public.devices d WHERE (d.study_id,d.participant_id)=(p.study_id,p.participant_id))
        UNION ALL
        (SELECT DISTINCT ON (participant_id,source_id,kind) participant_id,source_id,kind,
                jsonb_build_object('day',local_day,'observed',observed,'threshold',threshold)
         FROM quality ORDER BY participant_id,source_id,kind,local_day DESC,observed DESC)
        UNION ALL
        SELECT participant_id,source_id,
               CASE WHEN reason='refused' THEN 'REJECTED_RECORDS' ELSE 'PHONE_LOSSES' END,
               jsonb_agg(jsonb_build_object('day',count_day,'reason',reason,'total',total) ORDER BY count_day,reason)
        FROM counts GROUP BY participant_id,source_id,(reason='refused')
        UNION ALL
        (SELECT DISTINCT ON (p.participant_id,src.source_id) p.participant_id,src.source_id,'USAGE_HISTORY_EXPIRED',
               jsonb_build_object('first',u.first_occurred_at,'last',u.last_occurred_at)
        FROM enrolled p JOIN public.streams s USING (study_id,participant_id)
        JOIN public.upload_diagnostics u USING (stream_id)
        JOIN public.sources src ON src.name=CASE WHEN s.source_id=110 THEN 'ios_screen_time' ELSE 'android_usage_events' END
        JOIN public.uploads arrival USING (upload_id)
        WHERE u.issue_code=30 AND (u.diagnostic_day >= (now() AT TIME ZONE 'UTC')::date-1
                                 OR arrival.received_at>=now()-interval '1 day')
        ORDER BY p.participant_id,src.source_id,u.last_occurred_at DESC,u.first_occurred_at DESC)
    ) AS needed
    ON a.study_id = p_study AND a.cleared_at IS NULL AND a.participant_id = needed.participant_id
        AND a.kind = needed.kind AND a.source_id IS NOT DISTINCT FROM needed.source_id
    WHEN MATCHED THEN UPDATE SET last_seen_at = now(), details = needed.details
    WHEN NOT MATCHED BY TARGET THEN
        INSERT (study_id,participant_id,source_id,kind,first_seen_at,last_seen_at,details)
        VALUES (p_study,needed.participant_id,needed.source_id,needed.kind,now(),now(),needed.details)
    -- The backend opens and resolves refused-upload alerts as it answers each request (below).
    WHEN NOT MATCHED BY SOURCE AND a.study_id = p_study AND a.cleared_at IS NULL
        AND a.kind NOT IN ('SERVER_UPDATE_REQUIRED','UPLOAD_REQUEST_REFUSED')
        THEN UPDATE SET cleared_at = now();
END $$;
REVOKE ALL ON FUNCTION public.chronicle_refresh_alerts(uuid,jsonb) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_refresh_alerts(uuid,jsonb) TO chronicle_app;

-- A withdrawal must hide and retire even a previously acknowledged alert before
-- any future re-enrollment. A pause also ends the active silence interval.
CREATE FUNCTION public.chronicle_retire_alerts() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    UPDATE public.participant_alerts SET cleared_at = now()
    WHERE study_id = NEW.study_id AND participant_id = NEW.participant_id AND cleared_at IS NULL;
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_retire_alerts() FROM PUBLIC;
CREATE TRIGGER retire_alerts AFTER UPDATE OF participation_status,processing_blocked_at
    ON public.study_participants FOR EACH ROW
    WHEN (NEW.participation_status <> 'ENROLLED' OR NEW.processing_blocked_at IS NOT NULL)
    EXECUTE FUNCTION public.chronicle_retire_alerts();

CREATE FUNCTION public.chronicle_acknowledge_alert(p_study uuid, p_alert uuid, p_actor text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    UPDATE public.participant_alerts SET acknowledged_by=p_actor, acknowledged_at=now()
    WHERE study_id=p_study AND alert_id=p_alert AND cleared_at IS NULL AND acknowledged_at IS NULL
        AND nullif(btrim(p_actor),'') IS NOT NULL
        AND (public.chronicle_rls_is_admin() OR p_study IN (SELECT public.chronicle_authorized_study_ids()))
        AND NOT public.chronicle_has_participant_erasure(study_id,participant_id);
    RETURN FOUND;
END $$;
CREATE FUNCTION public.chronicle_clear_alert(p_study uuid, p_alert uuid) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    UPDATE public.participant_alerts SET cleared_at=now()
    WHERE study_id=p_study AND alert_id=p_alert AND cleared_at IS NULL
        AND (public.chronicle_rls_is_admin() OR p_study IN (SELECT public.chronicle_authorized_study_ids()))
        AND NOT public.chronicle_has_participant_erasure(study_id,participant_id);
    RETURN FOUND;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_acknowledge_alert(uuid,uuid,text),
    public.chronicle_clear_alert(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_acknowledge_alert(uuid,uuid,text),
    public.chronicle_clear_alert(uuid,uuid) TO chronicle_app;

-- An upload the server refused as a whole request never reaches a stream, so no arrival and no phone
-- counter shows it. The backend records it here after authenticating the device: either the app
-- needs a newer server release (SERVER_UPDATE_REQUIRED, one entry), or the server could not accept
-- the request on a route (UPLOAD_REQUEST_REFUSED, one entry per route). Values are server-made.
CREATE FUNCTION public.chronicle_record_upload_refusal(
    p_study uuid, p_participant text, p_kind text, p_detail jsonb
) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    stamp jsonb := to_jsonb(now());
    entry jsonb;
BEGIN
    IF NOT public.chronicle_rls_is_admin() THEN
        RAISE insufficient_privilege USING MESSAGE = 'Recording an upload refusal requires the system context';
    END IF;
    IF p_kind NOT IN ('SERVER_UPDATE_REQUIRED','UPLOAD_REQUEST_REFUSED')
       OR jsonb_typeof(p_detail) IS DISTINCT FROM 'object'
       OR (p_kind = 'UPLOAD_REQUEST_REFUSED') IS DISTINCT FROM (p_detail ? 'route')
       OR p_detail->>'device' !~ '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
       OR NOT p_detail ? 'device'
       OR EXISTS (
        SELECT FROM jsonb_each(p_detail) f
        WHERE f.key NOT IN ('device','route','code','app_build','min_server_release','server_release','error_id')
           OR jsonb_typeof(f.value) <> 'string' OR length(f.value #>> '{}') NOT BETWEEN 1 AND 128
    ) THEN
        RAISE invalid_parameter_value USING MESSAGE = 'Expected a refusal kind, its device and its server-made fields';
    END IF;
    entry := p_detail || jsonb_build_object('first', stamp, 'last', stamp, 'occurrence_count', 1);
    -- One entry for each device and route; a repeat keeps its first time and counts up.
    INSERT INTO public.participant_alerts AS a
        (study_id,participant_id,kind,source_id,first_seen_at,last_seen_at,details)
    SELECT p_study, p_participant, p_kind, NULL, now(), now(), jsonb_build_array(entry)
    FROM public.chronicle_alert_eligible e
    WHERE e.study_id = p_study AND e.participant_id = p_participant
    ON CONFLICT (study_id, participant_id, kind, source_id) WHERE cleared_at IS NULL DO UPDATE SET
        last_seen_at = now(),
        details = (
            SELECT coalesce(jsonb_agg(
                       CASE WHEN (d.value->>'device', d.value->>'route')
                                 IS NOT DISTINCT FROM (p_detail->>'device', p_detail->>'route')
                            THEN d.value || p_detail || jsonb_build_object('last', stamp, 'occurrence_count',
                                     coalesce((d.value->>'occurrence_count')::bigint, 0) + 1)
                            ELSE d.value END ORDER BY d.ordinality), '[]'::jsonb)
                   || CASE WHEN bool_or((d.value->>'device', d.value->>'route')
                                        IS NOT DISTINCT FROM (p_detail->>'device', p_detail->>'route'))
                           THEN '[]'::jsonb ELSE jsonb_build_array(entry) END
            FROM jsonb_array_elements(a.details) WITH ORDINALITY d
        );
    RETURN FOUND;
END $$;

-- The same device's next accepted request on that route (or, for SERVER_UPDATE_REQUIRED, its next
-- request this server release can serve) removes the entry. The alert closes with its last entry.
CREATE FUNCTION public.chronicle_resolve_upload_refusal(
    p_study uuid, p_participant text, p_kind text, p_device uuid, p_route text
) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF NOT public.chronicle_rls_is_admin() THEN
        RAISE insufficient_privilege USING MESSAGE = 'Resolving an upload refusal requires the system context';
    END IF;
    UPDATE public.participant_alerts a
    SET details = rest.details, cleared_at = CASE WHEN rest.details = '[]'::jsonb THEN now() END
    FROM (
        SELECT x.alert_id, coalesce((
                   SELECT jsonb_agg(d.value ORDER BY d.ordinality)
                   FROM jsonb_array_elements(x.details) WITH ORDINALITY d
                   WHERE (d.value->>'device', d.value->>'route') IS DISTINCT FROM (p_device::text, p_route)),
                   '[]'::jsonb) AS details
        FROM public.participant_alerts x
        WHERE x.study_id = p_study AND x.participant_id = p_participant AND x.kind = p_kind
          AND x.kind IN ('SERVER_UPDATE_REQUIRED','UPLOAD_REQUEST_REFUSED') AND x.cleared_at IS NULL
        FOR UPDATE
    ) rest
    WHERE a.alert_id = rest.alert_id AND rest.details IS DISTINCT FROM a.details;
    RETURN FOUND;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_record_upload_refusal(uuid,text,text,jsonb),
    public.chronicle_resolve_upload_refusal(uuid,text,text,uuid,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_record_upload_refusal(uuid,text,text,jsonb),
    public.chronicle_resolve_upload_refusal(uuid,text,text,uuid,text) TO chronicle_app;
