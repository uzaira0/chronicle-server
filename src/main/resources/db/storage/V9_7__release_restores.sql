-- Offline replay of an authenticated restore entry, before the replacement opens for uploads.
CREATE TABLE public.release_restores (
    op uuid PRIMARY KEY,
    ended_system bigint NOT NULL CHECK (ended_system <> 0),
    restored_system bigint NOT NULL CHECK (restored_system <> 0),
    restored_boundary pg_lsn NOT NULL CHECK (restored_boundary > '0/0'),
    new_system bigint NOT NULL CHECK (new_system <> 0),
    ended_timeline integer NOT NULL CHECK (ended_timeline > 0),
    restored_timeline integer NOT NULL CHECK (restored_timeline > 0),
    new_timeline integer NOT NULL CHECK (new_timeline > 0),
    UNIQUE (ended_system, ended_timeline),
    UNIQUE (new_system, new_timeline),
    CHECK ((ended_system, ended_timeline) <> (new_system, new_timeline)),
    CHECK ((restored_system, restored_timeline) <> (new_system, new_timeline))
) USING tde_heap;
REVOKE ALL ON public.release_restores FROM PUBLIC, chronicle_app;

CREATE FUNCTION public.chronicle_record_release_restore(
    op uuid, ended_system bigint, ended_timeline integer,
    restored_system bigint, restored_timeline integer, restored_boundary pg_lsn
) RETURNS void LANGUAGE plpgsql SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    entry public.release_restores;
BEGIN
    LOCK TABLE public.release_spans IN SHARE ROW EXCLUSIVE MODE;
    SELECT $1, $2, $4, $6, system_identifier, $3, $5, timeline INTO STRICT entry FROM public.chronicle_coverage();
    INSERT INTO public.release_restores SELECT entry.* ON CONFLICT DO NOTHING;
    IF NOT FOUND AND NOT EXISTS (SELECT FROM public.release_restores r WHERE r = entry) THEN
        RAISE check_violation USING MESSAGE = 'Conflicting restore evidence';
    END IF;
    -- At or beyond the read-before-snapshot boundary, neither presence nor loss follows from the mark.
    UPDATE public.release_spans s SET verdict = 1, verdict_restore_op = $1
    WHERE s.verdict IS NULL AND (s.accept_system_identifier, s.accept_timeline) = ($2, $3)
      AND ($2, $3) = ($4, $5) AND s.accept_mark < $6;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_record_release_restore(uuid,bigint,integer,bigint,integer,pg_lsn)
    FROM PUBLIC, chronicle_app;

-- Phones cannot write verdicts. The same restore judges late arrivals and original rows.
CREATE FUNCTION public.chronicle_check_release_marks() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    IF EXISTS (
        SELECT FROM arrivals a
        WHERE NOT EXISTS (SELECT FROM public.chronicle_coverage() c
            WHERE (c.system_identifier, c.timeline) = (a.accept_system_identifier, a.accept_timeline)
              AND a.accept_mark <= c.current_lsn
              AND (a.covered_through_at_release IS NULL OR a.covered_through_at_release <= c.backed_up_through))
        AND NOT EXISTS (SELECT FROM public.release_restores r
            WHERE (r.ended_system, r.ended_timeline) = (a.accept_system_identifier, a.accept_timeline))
    ) THEN
        RAISE check_violation USING MESSAGE = 'Unverified release generation or mark';
    END IF;
    UPDATE public.release_spans s SET verdict = 1, verdict_restore_op = r.op
    FROM arrivals a JOIN public.release_restores r ON
        (a.accept_system_identifier, a.accept_timeline) = (r.ended_system, r.ended_timeline)
    WHERE (s.stream_id, s.record_id) = (a.stream_id, a.record_id) AND s.verdict IS NULL
      AND (r.ended_system, r.ended_timeline) = (r.restored_system, r.restored_timeline)
      AND a.accept_mark < r.restored_boundary;
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION public.chronicle_check_release_marks() FROM PUBLIC, chronicle_app;
ALTER TABLE public.release_spans ADD CONSTRAINT release_mark_valid CHECK (
    accept_mark > '0/0' AND (covered_through_at_release IS NULL OR
        (covered_through_at_release > '0/0' AND covered_through_at_release <= accept_mark))
    AND (first_captured_at, first_captured_ns) <= (last_captured_at, last_captured_ns)
);
CREATE TRIGGER check_release_marks AFTER INSERT ON public.release_spans
    REFERENCING NEW TABLE AS arrivals FOR EACH STATEMENT EXECUTE FUNCTION public.chronicle_check_release_marks();
