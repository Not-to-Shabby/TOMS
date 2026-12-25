import type { Express, Request, RequestHandler, Response } from 'express';
import type { Pool } from 'pg';
import { z } from 'zod';
import type { RateLimiter } from './rateLimit';
import { OPEN_STATES, OPEN_TRIP_WINDOW_HOURS, RETURNED_STATES, RETURN_GRACE_MINUTES, STOP_NAMES, stopNameJoins } from './dashboard';

const uuidSchema = z.string().uuid();

export function registerReceiptRoutes(app: Express, { pool, limiter }: { pool: Pool; limiter: RateLimiter }) {
  // These lookups are the only unauthenticated reads that touch the database. One address gets a generous
  // allowance per minute, because a bus full of passengers on one mobile carrier can share an address.
  const gate: RequestHandler = (req, res, next) => {
    const wait = limiter.hit(req.ip ?? 'unknown');
    if (wait > 0) {
      res.setHeader('Retry-After', String(wait));
      return void res.status(429).json({ error: 'Too many requests. Try again shortly.' });
    }
    next();
  };

  // The answer for a card with no receipt to show: an inactive page for browsers, a 404 for API callers.
  const inactiveScan = (req: Request, res: Response, cardUuid: string) => {
    if (req.accepts('html')) {
      return void res.redirect(`/receipt/inactive?card=${encodeURIComponent(cardUuid)}`);
    }
    return void res.status(404).json({
      active: false,
      message: 'No active trip found for this card right now.',
      card_uuid: cardUuid,
    });
  };

  // Public static QR handler: /r/:card_uuid or /api/r/:card_uuid
  // When a passenger scans the QR code printed on their reusable card, it opens /r/:card_uuid
  const handleCardQr = async (req: Request, res: Response) => {
    const cardUuidParam = req.params.card_uuid;
    const parseRes = uuidSchema.safeParse(cardUuidParam);
    if (!parseRes.success) {
      if (req.accepts('html')) {
        return void res.redirect('/receipt/invalid');
      }
      return void res.status(400).json({ error: 'Invalid card UUID format' });
    }

    const cardUuid = parseRes.data;

    // A card that is lost, retired or suspended must not show a passenger's old receipt to whoever holds it.
    const card = await pool.query('SELECT status, vehicle_id FROM cards WHERE card_uuid = $1::uuid', [cardUuid]);
    const cardStatus = card.rows[0]?.status as string | undefined;
    if (cardStatus === 'lost' || cardStatus === 'retired' || cardStatus === 'suspended') {
      if (req.accepts('html')) {
        return void res.redirect(`/receipt/inactive?card=${encodeURIComponent(cardUuid)}&state=${cardStatus}`);
      }
      return void res.status(410).json({ active: false, card_status: cardStatus, message: 'This card is no longer in use.', card_uuid: cardUuid });
    }

    // Look up the latest trip associated with this card.
    // A reusable passenger card's QR code must only link to a receipt while the trip is actively open
    // (ASSIGNED_UNPAID or ASSIGNED_PAID within OPEN_TRIP_WINDOW_HOURS). Once the card is returned into
    // the Return Machine or returned to the conductor (or abandoned past 24 hours), scanning the physical
    // card must never disclose the previous passenger's private trip details.
    // A card registered to a vehicle follows only that vehicle's trips. A spare card may be used on any of them.
    const cardVehicle = (card.rows[0]?.vehicle_id as string | null | undefined) ?? null;
    const { rows } = await pool.query(
      `SELECT device_id, vehicle_id, receipt_token, current_state, paid, effective_at,
              (current_state IN ${OPEN_STATES} AND effective_at > now() - interval '${OPEN_TRIP_WINDOW_HOURS} hours') AS is_active_trip
       FROM trip_status
       WHERE card_uuid = $1::uuid AND ($2::text IS NULL OR vehicle_id = $2)
       ORDER BY effective_at DESC
       LIMIT 1`,
      [cardUuid, cardVehicle],
    );

    if (rows.length === 0) {
      return void inactiveScan(req, res, cardUuid);
    }

    const trip = rows[0];

    if (!trip.is_active_trip) {
      // Grace: a passenger who scans only as they get off still gets their receipt for a short while
      // after the card is handed back. A newer boarding always wins before this does — the trip above
      // is the card's latest, so once the next rider's card tap reaches the server, scanning shows
      // their own receipt, never the previous passenger's. The ?grace=1 hint lets the receipt page say
      // plainly that this is the card's previous trip.
      const grace = await pool.query(
        `SELECT 1 FROM events
         WHERE card_uuid = $1::uuid AND card_state IN ${RETURNED_STATES}
           AND (device_id = $2 OR vehicle_id = $3)
           AND effective_at > now() - interval '${RETURN_GRACE_MINUTES} minutes'
         LIMIT 1`,
        [cardUuid, trip.device_id, trip.vehicle_id],
      );
      if (grace.rowCount) {
        const graceUrl = `/receipt/${trip.receipt_token}?grace=1`;
        if (req.accepts('html')) {
          return void res.redirect(graceUrl);
        }
        return void res.json({
          active: true,
          card_uuid: cardUuid,
          receipt_token: trip.receipt_token,
          current_state: trip.current_state,
          paid: trip.paid,
          redirect_url: graceUrl,
          grace: true,
        });
      }
      return void inactiveScan(req, res, cardUuid);
    }

    const redirectUrl = `/receipt/${trip.receipt_token}`;

    if (req.accepts('html')) {
      return void res.redirect(redirectUrl);
    }

    res.json({
      active: true,
      card_uuid: cardUuid,
      receipt_token: trip.receipt_token,
      current_state: trip.current_state,
      paid: trip.paid,
      redirect_url: redirectUrl,
    });
  };

  app.get('/r/:card_uuid', gate, handleCardQr);
  app.get('/api/r/:card_uuid', gate, handleCardQr);

  // GET /api/receipt/:receipt_token - Fetch full digital receipt for a specific trip
  app.get('/api/receipt/:receipt_token', gate, async (req: Request, res: Response) => {
    const parseRes = uuidSchema.safeParse(req.params.receipt_token);
    if (!parseRes.success) {
      return void res.status(400).json({ error: 'Invalid receipt token format' });
    }
    const receiptToken = parseRes.data;

    const { rows } = await pool.query(
      `SELECT
         t.receipt_token,
         t.card_uuid,
         t.nfc_uid,
         t.boarding_stop_id,
         t.declared_destination_stop_id,
         t.actual_destination_stop_id,
         ${STOP_NAMES},
         t.discount_category_id,
         t.computed_fare_centavos,
         t.fare_centavos,
         t.discount_centavos,
         t.fare_version,
         t.override_reason,
         t.current_state,
         t.paid,
         t.recovered,
         t.effective_at,
         t.passenger_count,
         v.id AS vehicle_id,
         v.plate_number AS vehicle_plate,
         rt.name AS route_name,
         c.name AS conductor_name,
         e.passengers,
         fm.id AS matrix_id,
         fm.order_reference,
         fm.document_url AS ltfrb_document_url,
         fm.base_distance_km AS matrix_base_distance_km,
         fm.base_fare AS matrix_base_fare,
         fm.per_km_fare AS matrix_per_km_fare,
         fm.discounts AS matrix_discounts
       FROM trip_status t
       JOIN events e ON e.event_id = t.trip_event_id
       ${stopNameJoins('t')}
       LEFT JOIN vehicles v ON v.id = t.vehicle_id
       LEFT JOIN routes rt ON rt.id = v.assigned_route_id
       LEFT JOIN conductors c ON c.id = v.assigned_conductor_id
       LEFT JOIN LATERAL (
         SELECT * FROM fare_matrices
         WHERE (route_id = v.assigned_route_id OR route_id IS NULL) AND is_active = true
         ORDER BY (route_id IS NOT NULL) DESC, created_at DESC
         LIMIT 1
       ) fm ON true
       WHERE t.receipt_token = $1::uuid`,
      [receiptToken],
    );

    if (rows.length === 0) {
      return void res.status(404).json({ error: 'Receipt not found' });
    }

    const r = rows[0];
    // A name when there is one, otherwise the id the phone sent.
    const declared = r.declared_destination_stop_name ?? r.declared_destination_stop_id;
    const destination = r.actual_destination_stop_id ? (r.actual_destination_stop_name ?? r.actual_destination_stop_id) : declared;

    res.json({
      receipt_token: r.receipt_token,
      status: r.paid ? 'PAID' : 'UNPAID',
      card_state: r.current_state,
      // Set when the fare was paid after the card came back unpaid (the conductor's fare_recovered),
      // so the page can say how it was settled instead of implying it was paid at boarding.
      fare_recovered: !!r.recovered,
      boarding_stop: r.boarding_stop_name ?? r.boarding_stop_id,
      destination_stop: destination,
      declared_destination: declared,
      is_overridden: !!r.actual_destination_stop_id && r.actual_destination_stop_id !== r.declared_destination_stop_id,
      override_reason: r.override_reason,
      fare_cents: r.fare_centavos,
      fare_pesos: (r.fare_centavos / 100).toFixed(2),
      discount_cents: r.discount_centavos,
      discount_pesos: (r.discount_centavos / 100).toFixed(2),
      passenger_count: r.passenger_count || 1,
      passengers: Array.isArray(r.passengers) ? r.passengers : [],
      vehicle: {
        id: r.vehicle_id ?? 'Unknown',
        plate: r.vehicle_plate ?? 'N/A',
      },
      route_name: r.route_name ?? 'Transit Route',
      conductor_name: r.conductor_name ?? 'Assigned Conductor',
      timestamp: r.effective_at,
      // Only a matrix that is on file is shown. Nothing is filled in for a missing one, so a receipt never
      // states a rate that was not configured.
      ltfrb:
        r.matrix_id == null
          ? { configured: false }
          : {
              configured: true,
              order_reference: r.order_reference ?? null,
              document_url: r.ltfrb_document_url ?? null,
              base_fare: Number(r.matrix_base_fare),
              base_distance_km: Number(r.matrix_base_distance_km),
              per_km_fare: Number(r.matrix_per_km_fare),
              discounts: r.matrix_discounts ?? {},
            },
    });
  });
}
