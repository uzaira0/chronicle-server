-- chronicle:destructive-approved The separated data types (work order 19 Dec 2026) start every server empty; the two
-- replaced CHECK constraints only widen what upload_diagnostics accepts and the answer column only becomes nullable.
SET LOCAL lock_timeout = 0;
SET LOCAL statement_timeout = 0;

-- Chronicle Diagnostics: the Shared Device Use module family and the six Android issue codes of 19 Dec 2026.
-- USAGE_HISTORY_EXPIRED stays server-assigned and is not stored here (contract-drift-diff.py).
ALTER TABLE public.upload_diagnostics DROP CONSTRAINT upload_diagnostics_issue_code_check;
ALTER TABLE public.upload_diagnostics ADD CONSTRAINT upload_diagnostics_issue_code_check CHECK ((issue_code IN (
    'DESTINATION_MISSING',
    'DESTINATION_IDENTITY_MISMATCH',
    'DESTINATION_SOURCE_DEVICE_MISSING',
    'DESTINATION_SETUP_INCOMPLETE',
    'DESTINATION_DISABLED',
    'DESTINATION_NONCANONICAL',
    'DESTINATION_CREDENTIAL_INCOMPLETE',
    'HTTP_SERVER_ERROR',
    'HTTP_CLIENT_ERROR',
    'TIMEOUT',
    'DNS_FAILURE',
    'TLS_FAILURE',
    'CONNECTION_FAILURE',
    'UPLOAD_FAILURE',
    'APP_CRASH',
    'APP_CRASH_NATIVE',
    'APP_ANR',
    'SAMPLE_QUARANTINED',
    'LOCAL_BUFFER_OVERFLOW',
    'LOCAL_REQUEUE_OVERFLOW',
    'LOCAL_WRITE_FAILED',
    'LOCAL_SHUTDOWN_DROPPED',
    'COLLECTION_GATE_DROPPED',
    'MODULE_POLICY_ERASED',
    'DIRECT_BOOT_CAPACITY_DROPPED',
    'DIRECT_BOOT_CORRUPT_RECORD',
    'COLLECTION_PAUSED_STORAGE',
    'COLLECTION_ACCESS_MISSING',
    'PROCESS_EXIT',
    'CHRONICLE_UPDATED',
    'USAGE_LOG_READ',
    'CHRONICLE_STANDBY_BUCKET',
    'CHRONICLE_BACKGROUND_RESTRICTION',
    'SHARED_DEVICE_PROMPT',
    'UNRECOGNIZED_ISSUE'
)));
ALTER TABLE public.upload_diagnostics DROP CONSTRAINT upload_diagnostics_module_family_check;
ALTER TABLE public.upload_diagnostics ADD CONSTRAINT upload_diagnostics_module_family_check CHECK ((module_family IN (
    'USAGE_LIFECYCLE',
    'BATTERY',
    'DEVICE_TELEMETRY',
    'SENSOR',
    'APP_RUNTIME',
    'INTERACTION',
    'AUDIO_ACTIVITY',
    'AUDIO_CONTENT',
    'NOTIFICATION',
    'SLEEP',
    'ACTIVITY_RECOGNITION',
    'HEALTH',
    'CONNECTIVITY',
    'APP_NETWORK',
    'DEVICE_SETTINGS',
    'LOCAL_STORE',
    'SHARED_DEVICE_USE'
)));

-- App Usage keeps the service class of types 19/20 and the standby bucket of type 11.
ALTER TABLE public.chronicle_usage_events ADD COLUMN IF NOT EXISTS service_class text;
ALTER TABLE public.chronicle_usage_events ADD COLUMN IF NOT EXISTS standby_bucket integer;

-- An unanswered iPhone Shared Device Use prompt has no answer.
ALTER TABLE public.ios_user_identification ALTER COLUMN answer DROP NOT NULL;

-- The optional participant limit (null is unlimited).
ALTER TABLE public.study_limits ADD COLUMN IF NOT EXISTS participant_limit integer
    CHECK (participant_limit IS NULL OR participant_limit BETWEEN 1 AND 100000);
