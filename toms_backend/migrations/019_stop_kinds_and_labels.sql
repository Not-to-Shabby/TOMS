-- TOMS v2: shaping points on a path, and names for stops that trips still refer to after the stop is removed.

-- 'stop'  = a place passengers board or get off. Sent to the phones.
-- 'shape' = only bends the drawn line along the road. Never sent to the phones, has no name.
-- Every existing row stays a stop.
ALTER TABLE route_stops ADD COLUMN kind text NOT NULL DEFAULT 'stop' CHECK (kind IN ('stop', 'shape'));

-- Trips store a stop's id as text and never its name. When a stop is deleted, by an edit or because its path or
-- route was deleted, its name is kept here so reports can still say which stop a past trip meant.
CREATE TABLE removed_stops (
    stop_id    integer PRIMARY KEY,
    route_id   integer NOT NULL,
    path_id    integer,
    name       text NOT NULL,
    lat        double precision NOT NULL,
    lon        double precision NOT NULL,
    radius_m   integer NOT NULL,
    removed_at timestamptz NOT NULL DEFAULT now()
);

CREATE FUNCTION keep_removed_stop() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO removed_stops (stop_id, route_id, path_id, name, lat, lon, radius_m)
    VALUES (OLD.id, OLD.route_id, OLD.path_id, OLD.name, OLD.lat, OLD.lon, OLD.radius_m)
    ON CONFLICT (stop_id) DO NOTHING;
    RETURN NULL;
END
$$;

CREATE TRIGGER route_stops_keep_removed AFTER DELETE ON route_stops
    FOR EACH ROW WHEN (OLD.kind = 'stop') EXECUTE FUNCTION keep_removed_stop();

-- One name per stop id, as the text trips store. A stop that still exists wins over its archived row.
CREATE VIEW stop_labels AS
SELECT s.id::text AS stop_id, s.name FROM route_stops s WHERE s.kind = 'stop'
UNION ALL
SELECT r.stop_id::text, r.name FROM removed_stops r
WHERE NOT EXISTS (SELECT 1 FROM route_stops s WHERE s.id = r.stop_id);
