-- The isolated observation fixture has no settings ledger or reconciliation receipts.
DO $migration$
DECLARE
    writer text;
BEGIN
    IF to_regclass('public.restore_continuity_reconciliations') IS NULL THEN RETURN; END IF;
    ALTER TABLE public.restore_continuity_reconciliations
        DROP CONSTRAINT restore_continuity_reconciliations_contract_version_check,
        ADD CONSTRAINT restore_continuity_reconciliations_contract_version_check CHECK (contract_version IN (8, 9));

    -- Retain the trigger-only writer, search path, owner and ACLs on both bootstrap paths.
    writer := pg_get_functiondef('public.record_data_collection_settings_revision()'::regprocedure);
    IF strpos(writer, 'restored_issued_at TIMESTAMPTZ;') = 0
       OR strpos(writer, 'SELECT restored.issued_at INTO restored_issued_at') = 0
       OR strpos(writer, 'issued_at, receipt_provenance)') = 0
       OR strpos(writer, 'COALESCE(restored_issued_at, now()), 1)') = 0 THEN
        RAISE EXCEPTION 'Unexpected collection revision writer';
    END IF;
    writer := replace(writer, 'restored_issued_at TIMESTAMPTZ;',
                      'restored_issued_at TIMESTAMPTZ; provenance smallint; signing_key uuid;');
    writer := replace(writer, 'SELECT restored.issued_at INTO restored_issued_at', $query$
        SELECT restored.issued_at, (to_jsonb(restored)->>'receipt_provenance')::smallint,
               (to_jsonb(restored)->>'signing_key_id')::uuid
        INTO restored_issued_at, provenance, signing_key$query$);
    writer := replace(writer, 'issued_at, receipt_provenance)', 'issued_at, receipt_provenance, signing_key_id)');
    -- Only direct writes and v8 receipts without these fields use unsigned provenance.
    EXECUTE replace(writer, 'COALESCE(restored_issued_at, now()), 1)',
                    'COALESCE(restored_issued_at, now()), COALESCE(provenance, 1), signing_key)');
END $migration$;
