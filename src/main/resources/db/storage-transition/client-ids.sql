-- NULL keys cannot be retried. An ambiguous legacy key must never acknowledge one arbitrary row.
DO $$
BEGIN
    WITH identities AS (
        SELECT stream_id, original_id AS client_id, record_id FROM public.v17_record_identity
        UNION ALL SELECT stream_id, client_event_id, record_id FROM public.v17_usage_identity
        UNION ALL SELECT stream_id, client_record_id::text, record_id FROM public.v17_screen_time_identity
        UNION ALL SELECT stream_id, event_id, record_id FROM public.v17_diagnostic_identity
    )
    INSERT INTO public.client_record_ids
    SELECT i.* FROM identities i
    WHERE i.client_id IS NOT NULL AND NOT EXISTS (
        SELECT FROM public.client_record_ids c
        WHERE (c.stream_id, c.client_id, c.record_id) = (i.stream_id, i.client_id, i.record_id)
    );
    INSERT INTO public.client_sensor_ids
    SELECT stream_id, capture_seq, sample_id, original_position FROM public.historical_sensor_samples h
    WHERE NOT EXISTS (
        SELECT FROM public.client_sensor_ids c
        WHERE (c.stream_id, c.capture_seq, c.sample_id, c.original_position) =
              (h.stream_id, h.capture_seq, h.sample_id, h.original_position)
    );
END $$;
