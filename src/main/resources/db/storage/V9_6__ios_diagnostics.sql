-- Existing diagnostic readers resolve these shared labels through code_values.
INSERT INTO public.code_values (code_list, code, name) VALUES
    ('V17DiagnosticIssue', 30, 'USAGE_HISTORY_EXPIRED'),
    ('UploadLossReason', 1, 'refused'),
    ('UploadLossReason', 2, 'dropped'),
    ('UploadLossReason', 3, 'deleted'),
    ('UploadLossReason', 4, 'quarantined'),
    ('UploadLossReason', 5, 'held'),
    ('UploadLossReason', 6, 'excluded'),
    ('UploadLossReason', 7, 'unknown'),
    ('UploadLossReason', 8, 'expired'),
    ('UploadLossReason', 9, 'released_unconfirmed');
