DO $$
DECLARE
    m record;
BEGIN
    SELECT * INTO STRICT m FROM public.chronicle_coverage();
    ASSERT m.backed_up_through IS NULL;
    ASSERT m.system_identifier = (SELECT system_identifier FROM pg_control_system());
    ASSERT m.timeline = (SELECT timeline_id FROM pg_control_checkpoint());
    ASSERT NOT public.chronicle_publish_coverage(m.system_identifier + 1, m.timeline, m.current_lsn);
    ASSERT NOT public.chronicle_publish_coverage(m.system_identifier, m.timeline + 1, m.current_lsn);
    ASSERT NOT public.chronicle_publish_coverage(m.system_identifier, m.timeline, 'FFFFFFFF/FFFFFFFF');
    ASSERT public.chronicle_publish_coverage(m.system_identifier, m.timeline, m.current_lsn);
    ASSERT public.chronicle_publish_coverage(m.system_identifier, m.timeline, m.current_lsn);
    ASSERT NOT public.chronicle_publish_coverage(m.system_identifier, m.timeline, m.current_lsn - 1::numeric);
    ASSERT (SELECT backed_up_through = m.current_lsn FROM public.chronicle_coverage());
    UPDATE public.backup_coverage SET timeline = timeline + 1;
    ASSERT (SELECT backed_up_through IS NULL FROM public.chronicle_coverage());
    UPDATE public.backup_coverage SET timeline = m.timeline, backed_up_through = 'FFFFFFFF/FFFFFFFF';
    ASSERT (SELECT backed_up_through IS NULL FROM public.chronicle_coverage());
    DELETE FROM public.backup_coverage;
END;
$$;
SET LOCAL ROLE chronicle_app;
DO $$
BEGIN
    ASSERT (SELECT current_lsn IS NOT NULL AND backed_up_through IS NULL FROM public.chronicle_coverage());
    ASSERT NOT has_table_privilege('public.backup_coverage', 'INSERT,UPDATE,DELETE');
    ASSERT NOT has_function_privilege('public.chronicle_publish_coverage(bigint,integer,pg_lsn)', 'EXECUTE');
END;
$$;
