-- Install last in the same transaction as the ordered storage.list scripts.
-- Flyway's service history is independent of this PG19 baseline.
DO $$
BEGIN
    IF current_setting('server_version_num')::integer / 10000 <> 19
       OR current_setting('default_table_access_method') <> 'tde_heap'
       OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace
                  AND c.relkind IN ('r','i') AND public.pg_tde_is_encrypted(c.oid) IS DISTINCT FROM true)
       OR EXISTS (SELECT FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                  WHERE c.relnamespace = 'public'::regnamespace AND NOT (i.indisvalid AND i.indisready))
       OR EXISTS (SELECT FROM pg_class c WHERE c.oid IN (
                        'public.studies'::regclass, 'public.study_participants'::regclass,
                        'public.devices'::regclass, 'public.data_deletion_operations'::regclass,
                        'public.streams'::regclass)
                  AND (NOT c.relrowsecurity OR NOT c.relforcerowsecurity
                       OR pg_has_role('chronicle_app', c.relowner, 'MEMBER')))
       OR NOT EXISTS (SELECT FROM public.sources)
       OR NOT EXISTS (SELECT FROM public.code_values)
       OR (SELECT count(*) FROM public.participant_token_keys WHERE is_singleton AND length(key_bytes) = 32) <> 1
       OR has_any_column_privilege('chronicle_app', 'public.participant_token_keys', 'SELECT') THEN
        RAISE EXCEPTION 'Incomplete or unprotected PG19 storage baseline';
    END IF;
END $$;

CREATE TABLE public.chronicle_storage_history (
    baseline text PRIMARY KEY,
    installed_at timestamptz NOT NULL DEFAULT clock_timestamp()
) USING tde_heap;
REVOKE ALL ON public.chronicle_storage_history FROM PUBLIC, chronicle, chronicle_app, chronicle_admin;
INSERT INTO public.chronicle_storage_history (baseline) VALUES ('pg19-1');
GRANT SELECT (baseline) ON public.chronicle_storage_history TO chronicle_app, chronicle_admin, chronicle;
