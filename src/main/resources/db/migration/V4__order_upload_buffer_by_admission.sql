-- The earliest buffered copy of a phone record owns its receipt even when wall time moves backward.
ALTER TABLE public.upload_buffer ADD COLUMN enqueue_order bigint GENERATED ALWAYS AS IDENTITY;
CREATE INDEX upload_buffer_drain_order_idx ON public.upload_buffer (upload_type, enqueue_order);
