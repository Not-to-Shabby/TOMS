-- TOMS v2: which late payments (fare_recovered) count as collected.

-- Until now any fare_recovered of the trip's own phone or vehicle made the trip paid. A late payment is only possible
-- for a card that came back unpaid, and never after the fare was written off (release is final, see
-- documentation/v2_decisions.md). Any other fare_recovered is kept and shown as a record to check
-- (GET /api/analytics/uncollected), but it no longer adds revenue or marks a receipt as paid.
-- `recovered` follows the same rule. `written_off` is new, at the end; nothing else in the view changed.

-- Write-offs stored before ingest set their trip_id carry the trip only in the payload.
CREATE INDEX events_old_write_off_idx ON events ((payload->>'tripId'))
    WHERE event_type = 'fare_written_off' AND trip_id IS NULL;
-- A trip names its shift only by the id in the payload.
CREATE INDEX events_shift_idx ON events ((payload->>'shiftId'))
    WHERE event_type IN ('shift_started', 'shift_ended');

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
    ) OR late.counts AS paid,
    t.effective_at,
    t.received_at,
    t.delivery_channel,
    t.clock_suspect,
    t.passenger_count,
    t.receipt_token,
    late.counts AS recovered,
    off.written AS written_off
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
CROSS JOIN LATERAL (
    SELECT EXISTS (
        SELECT 1 FROM events s
        WHERE s.trip_id = t.trip_id
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'fare_written_off'
    ) OR EXISTS (
        SELECT 1 FROM events s
        WHERE s.payload->>'tripId' = t.trip_id::text AND s.trip_id IS NULL
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'fare_written_off'
    ) AS written
) off
CROSS JOIN LATERAL (
    SELECT EXISTS (
        SELECT 1 FROM events s
        WHERE s.trip_id = t.trip_id
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'fare_recovered'
    ) AND EXISTS (
        SELECT 1 FROM events s
        WHERE s.trip_id = t.trip_id
          AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
          AND s.event_type = 'card_state_changed'
          AND s.card_state = 'RETURNED_UNPAID'
    ) AND NOT off.written AS counts
) late
WHERE t.event_type = 'trip_created';
