-- The isolated observation fixture has no audit tables. Both service layouts install this after controls.
DO $migration$
BEGIN
    IF to_regclass('public.audit') IS NULL AND to_regclass('public.study_settings_audit') IS NULL THEN RETURN; END IF;

    -- Both the direct writer and the forwarding trigger use ON CONFLICT DO NOTHING.
    -- Only an identical event may reuse its ID. Keep the separate deletion outbox key unchanged.
    CREATE FUNCTION public.chronicle_check_audit_replay() RETURNS trigger
    LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp SET row_security = off AS $guard$
    DECLARE
        previous public.audit%ROWTYPE;
    BEGIN
        -- Serialize first inserts as well as retries. The following SELECT gets a fresh READ COMMITTED snapshot.
        PERFORM pg_advisory_xact_lock(hashtextextended(NEW.event_id::text, 91357));
        SELECT * INTO previous FROM public.audit WHERE event_id = NEW.event_id;
        -- Compare all typed fields, including NULLs and the original JSON text.
        IF FOUND AND record_send(previous) IS DISTINCT FROM record_send(NEW) THEN
            RAISE EXCEPTION 'Conflicting audit event ID reuse' USING ERRCODE = '23505';
        END IF;
        RETURN NEW;
    END
    $guard$;
    REVOKE ALL ON FUNCTION public.chronicle_check_audit_replay() FROM PUBLIC, chronicle_app;
    CREATE TRIGGER chronicle_check_audit_replay BEFORE INSERT ON public.audit
        FOR EACH ROW EXECUTE FUNCTION public.chronicle_check_audit_replay();
END
$migration$;
