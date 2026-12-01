ALTER TABLE public.upload_diagnostics
    ADD COLUMN capture_hold_reason text,
    ADD CONSTRAINT upload_diagnostics_capture_hold_reason_check CHECK (
        capture_hold_reason IS NULL OR (
            issue_code = 'SAMPLE_QUARANTINED' AND capture_hold_reason IN (
                'ORIGINAL_AUTHORIZATION_MISSING', 'CAPTURE_CLOCK_DISPUTED', 'SERVER_REFUSED_CAPTURE'
            )
        )
    );
