-- Existing diagnostic readers resolve these shared labels through code_values.
INSERT INTO public.code_values (code_list, code, name) VALUES
    ('V17DiagnosticIssue', 30, 'USAGE_HISTORY_EXPIRED'),
    -- iPhone Chronicle Diagnostics codes; PROCESS_EXIT and CHRONICLE_UPDATED are shared with Android (V9_0),
    -- whose list ends at SHARED_DEVICE_PROMPT (36).
    ('V17DiagnosticIssue', 37, 'SCREEN_TIME_ACCESS_WITHDRAWN'),
    ('V17DiagnosticIssue', 38, 'SCREEN_TIME_ACCESS_RESTORED'),
    ('V17DiagnosticIssue', 39, 'SCREEN_TIME_READ'),
    ('V17DiagnosticIssue', 40, 'BACKGROUND_REFRESH_CHANGED'),
    ('V17DiagnosticIssue', 41, 'LOW_POWER_MODE_CHANGED'),
    ('V17DiagnosticIssue', 42, 'CLOCK_CHANGED'),
    ('V17DiagnosticIssue', 43, 'TIME_ZONE_CHANGED'),
    ('V17DiagnosticIssue', 44, 'IOS_UPDATED'),
    ('UploadLossReason', 1, 'refused'),
    ('UploadLossReason', 2, 'dropped'),
    ('UploadLossReason', 3, 'deleted'),
    ('UploadLossReason', 4, 'quarantined'),
    ('UploadLossReason', 5, 'held'),
    ('UploadLossReason', 6, 'excluded'),
    ('UploadLossReason', 7, 'unknown'),
    ('UploadLossReason', 8, 'expired'),
    ('UploadLossReason', 9, 'released_unconfirmed');
