-- TOMS v2: a trip's state and payment come only from the phone that made the trip, or from a phone on the same vehicle.

-- The view matched later events to a trip by trip_id alone. Now an event counts only when it was sent by the same
-- device as the trip, or by a device enrolled on the trip's vehicle (a replacement phone). device_id is the
-- authenticated sender and vehicle_id is set by the server from the enrolment, so neither is the phone's own claim.
-- Events that do not match are kept: they stay in the event log and the audit page, they just do not change the trip.
-- Nothing else in the view changed; the columns are the same, in the same order, as in migration 011.
CREATE OR REPLACE VIEW trip_status AS
SELECT
    t.trip_id,
    t.event_id                      AS trip_event_id,
    t.device_id,
    t.vehicle_id,
    t.card_uuid,
    t.nfc_uid,
    t.boarding_stop_id,
    t.declared_destination_stop_id,
    t.actual_destination_stop_id,
    t.discount_category_id,
    t.computed_fare_centavos,
    t.fare_centavos,
    t.discount_centavos,
    t.fare_version,
    t.override_reason,
    t.gps_lat,
    t.gps_lon,
    t.occurred_at,
    COALESCE(last_state.card_state, 'ASSIGNED_UNPAID') AS current_state,
    EXISTS (
        SELECT 1 FROM events s
        WHERE s.trip_id = t.trip_id
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'card_state_changed'
          AND s.card_state IN ('ASSIGNED_PAID', 'RETURNED')
    ) OR EXISTS (
        SELECT 1 FROM events s
        WHERE s.trip_id = t.trip_id
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'fare_recovered'
    ) AS paid,
    t.effective_at,
    t.received_at,
    t.delivery_channel,
    t.clock_suspect,
    t.passenger_count,
    t.receipt_token,
    EXISTS (
        SELECT 1 FROM events s
        WHERE s.trip_id = t.trip_id
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'fare_recovered'
    ) AS recovered
FROM events t
LEFT JOIN LATERAL (
    SELECT s.card_state
    FROM events s
    WHERE s.trip_id = t.trip_id
      AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
      AND s.event_type = 'card_state_changed'
    ORDER BY s.occurred_at DESC, s.local_seq DESC, s.id DESC
    LIMIT 1
) last_state ON true
WHERE t.event_type = 'trip_created';
