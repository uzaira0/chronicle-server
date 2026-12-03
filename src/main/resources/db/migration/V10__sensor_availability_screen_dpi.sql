-- Sensor availability reports the phone's exact physical pixels per inch on each axis (DisplayMetrics.xdpi and
-- ydpi), beside the existing width, height, density bucket and rotation, so the physical screen size follows:
-- screen_width_pixels / screen_xdpi by screen_height_pixels / screen_ydpi inches, in the reported rotation.
-- Rhizome creates the columns itself on a fresh install (ChroniclePostgresTables.ANDROID_DEVICE_SENSOR_AVAILABILITY);
-- an upgraded install gets them here, so every ADD COLUMN tolerates an existing column. Existing rows keep NULLs
-- until the device's next report replaces its snapshot.
ALTER TABLE public.android_device_sensor_availability
    ADD COLUMN IF NOT EXISTS screen_xdpi real,
    ADD COLUMN IF NOT EXISTS screen_ydpi real;

COMMENT ON COLUMN public.android_device_sensor_availability.screen_xdpi IS 'Exact physical pixels per inch along the screen X axis (DisplayMetrics.xdpi); NULL when the app did not report it.';
COMMENT ON COLUMN public.android_device_sensor_availability.screen_ydpi IS 'Exact physical pixels per inch along the screen Y axis (DisplayMetrics.ydpi); NULL when the app did not report it.';
