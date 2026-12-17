-- Prepared offline from authenticated capture provenance. Hashes bind rows, not their origin.
CREATE TABLE public.v17_sensor_evidence (
    source_row_id bigint PRIMARY KEY REFERENCES chronicle_v17.android_sensor_data (legacy_row_id) ON DELETE CASCADE,
    source_sha256 bytea NOT NULL CHECK (octet_length(source_sha256) = 32),
    first_row_id bigint NOT NULL CHECK (first_row_id > 0),
    original_position integer NOT NULL CHECK (original_position BETWEEN 0 AND 31999),
    sample_count integer NOT NULL CHECK (sample_count BETWEEN original_position + 1 AND 32000),
    stream_id bigint NOT NULL REFERENCES public.streams ON DELETE CASCADE,
    upload_id bigint NOT NULL REFERENCES public.uploads ON DELETE CASCADE,
    receipt_sha256 bytea NOT NULL CHECK (octet_length(receipt_sha256) = 32),
    build_id integer NOT NULL REFERENCES public.builds,
    build_sha256 bytea NOT NULL CHECK (octet_length(build_sha256) = 32),
    CHECK ((original_position = 0) = (source_row_id = first_row_id)),
    UNIQUE (first_row_id, original_position)
) USING tde_heap;
REVOKE ALL ON public.v17_sensor_evidence FROM PUBLIC, chronicle, chronicle_app, chronicle_admin, chronicle_maintenance;
ALTER TABLE public.historical_sensor_samples ADD FOREIGN KEY (source_row_id)
    REFERENCES public.v17_sensor_evidence (source_row_id);
