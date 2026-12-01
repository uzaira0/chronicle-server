-- psql variables: study_id and operation_id. This query requires authorized visibility of all scoped tables.
BEGIN TRANSACTION ISOLATION LEVEL REPEATABLE READ READ ONLY;

WITH authority AS MATERIALIZED (
    SELECT o.operation_id, o.study_id, o.participant_block_token, o.started_at,
           o.started_at BETWEEN o.created_at AND o.completed_at AS recorded_time_order_is_consistent,
           extract(epoch FROM o.started_at) * 1000 AS cutoff_millis
    FROM public.data_deletion_operations o
    JOIN public.data_deletion_tombstones t ON t.operation_id = o.operation_id
      AND t.mode = o.mode AND t.registry_version = o.registry_version
      AND t.participant_ref IS NOT DISTINCT FROM o.participant_ref
      AND t.completed_at = o.completed_at AND t.proof_hash = o.proof_hash
    JOIN public.participant_purge_cutoffs c ON c.study_id = o.study_id
      AND c.participant_block_token = o.participant_block_token AND c.cutoff >= o.started_at
    WHERE o.study_id = :'study_id'::uuid AND o.operation_id = :'operation_id'::uuid
      AND o.mode = 'COLLECTED_DATA_PURGE' AND o.status = 'COMPLETED'
      AND o.started_at IS NOT NULL
)
SELECT a.operation_id, a.started_at AS recorded_original_cutoff, a.recorded_time_order_is_consistent, (
    SELECT count(*) FROM public.app_network_usage e
    WHERE e.study_id = a.study_id
      AND public.chronicle_participant_block_token(e.study_id, e.participant_id) = a.participant_block_token
      AND e.bucket_start_millis < e.bucket_end_millis AND e.bucket_start_millis < a.cutoff_millis
) AS network_intervals_starting_before_cutoff, (
    SELECT count(*) FROM public.health_metrics e
    WHERE e.study_id = a.study_id
      AND public.chronicle_participant_block_token(e.study_id, e.participant_id) = a.participant_block_token
      AND e.start_millis < e.end_millis AND e.start_millis < a.cutoff_millis
) AS health_intervals_starting_before_cutoff, (
    SELECT count(*) FROM public.sleep_events e
    WHERE e.study_id = a.study_id AND e.event_type = 'SEGMENT'
      AND public.chronicle_participant_block_token(e.study_id, e.participant_id) = a.participant_block_token
      AND e.segment_start_millis < e.segment_end_millis AND e.segment_start_millis < a.cutoff_millis
) AS sleep_segments_starting_before_cutoff, (
    SELECT count(*) FROM public.ios_screen_time_usage e
    WHERE e.study_id = a.study_id
      AND public.chronicle_participant_block_token(e.study_id, e.participant_id) = a.participant_block_token
      AND least(e.captured_at, e.observation_start) < a.started_at
) AS screen_time_intervals_starting_before_cutoff
FROM authority a;

COMMIT;
