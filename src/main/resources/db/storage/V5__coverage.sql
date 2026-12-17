-- Only the backup job may publish, after verifying the complete set at every required location.
-- Exclude these rows from logical restores. A new cluster or timeline starts without coverage.
CREATE TABLE public.backup_coverage (
    system_identifier bigint NOT NULL,
    timeline integer NOT NULL CHECK (timeline > 0),
    backed_up_through pg_lsn NOT NULL CHECK (backed_up_through > '0/0'),
    PRIMARY KEY (system_identifier, timeline)
) USING tde_heap;
REVOKE ALL ON public.backup_coverage FROM PUBLIC, chronicle_app;

-- Use the active WAL filename, since the last checkpoint can predate promotion.
CREATE FUNCTION public.chronicle_coverage()
RETURNS TABLE (system_identifier bigint, timeline integer, current_lsn pg_lsn, backed_up_through pg_lsn)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    WITH mark AS MATERIALIZED (
        SELECT system_identifier, pg_current_wal_lsn() AS current_lsn
        FROM pg_control_system() WHERE NOT pg_is_in_recovery()
    ), identity_pair AS (
        SELECT system_identifier, current_lsn,
            ('x' || left(pg_walfile_name(current_lsn), 8))::bit(32)::integer AS timeline
        FROM mark
    )
    SELECT p.system_identifier, p.timeline, p.current_lsn, b.backed_up_through
    FROM identity_pair p
    LEFT JOIN public.backup_coverage b ON b.system_identifier = p.system_identifier
        AND b.timeline = p.timeline AND b.backed_up_through <= p.current_lsn
    WHERE p.timeline > 0 AND p.current_lsn > '0/0'
$$;
REVOKE ALL ON FUNCTION public.chronicle_coverage() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.chronicle_coverage() TO chronicle_app;

CREATE FUNCTION public.chronicle_publish_coverage(bigint, integer, pg_lsn)
RETURNS boolean LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    INSERT INTO public.backup_coverage AS b
    SELECT $1, $2, $3 FROM public.chronicle_coverage() c
    WHERE c.system_identifier = $1 AND c.timeline = $2 AND $3 > '0/0' AND $3 <= c.current_lsn
    ON CONFLICT (system_identifier, timeline) DO UPDATE
        SET backed_up_through = EXCLUDED.backed_up_through
        WHERE b.backed_up_through <= EXCLUDED.backed_up_through;
    RETURN FOUND;
END;
$$;
REVOKE ALL ON FUNCTION public.chronicle_publish_coverage(bigint, integer, pg_lsn) FROM PUBLIC, chronicle_app;
