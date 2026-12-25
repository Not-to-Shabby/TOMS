import type { Express, Request, RequestHandler, Response } from 'express';
import type { Pool } from 'pg';
import { z } from 'zod';
import { csvText, OPEN_STATES } from './dashboard';

/**
 * Fares that were not collected when they should have been, trip by trip.
 *
 * A trip is in one group only, decided in this order:
 *   1. collected the normal way (the card was marked paid): in no group;
 *   2. written_off: the conductor recorded the fare as uncollected. Final, so a later payment does not move it;
 *   3. paid_late: the card came back unpaid and the fare was paid after that. This money IS in the revenue;
 *   4. still_unpaid: the card is still out or came back unpaid, and the trip's shift has ended;
 *   5. unaccounted: none of the above and the card is no longer out (lost, or an alarm cleared without a payment).
 * An unpaid trip whose shift is not known to have ended is in no group; those are only counted, in `left_out`.
 *
 * As in trip_status, only events from the trip's own phone or vehicle count. Amounts are the trip's own fare, never the
 * amount a later event carried; when the two differ the trip is flagged.
 */
export const GROUPS = ['still_unpaid', 'written_off', 'paid_late', 'unaccounted'] as const;
type Group = (typeof GROUPS)[number];

/** Something about a trip's records that does not fit together, for a person to look at. */
type Flag =
  | 'amount_mismatch' // a write-off or late payment carried another amount than the fare
  | 'payment_and_write_off' // a late payment and a write-off for the same fare: the payment is not counted
  | 'payment_without_unpaid_return' // a late payment for a card that never came back unpaid: not counted
  | 'written_off_but_paid'; // a write-off for a fare that was already marked paid: the payment counts

const querySchema = z.object({
  days: z.coerce.number().refine((d) => [7, 14, 30].includes(d), { message: 'must be 7, 14 or 30' }).default(7),
  vehicle_id: z.string().trim().max(64).default(''),
  conductor: z.string().trim().max(64).default(''),
});
type Query = z.infer<typeof querySchema>;

interface TripRow {
  trip_event_id: string;
  trip_id: string;
  device_id: string;
  vehicle_id: string | null;
  nfc_uid: string;
  fare: number;
  boarded_at: Date;
  state: string;
  written_off: boolean;
  recovered: boolean;
  paid_normally: boolean;
  returned_unpaid: boolean;
  shift_id: string | null;
  later: { type: string; amount: unknown; at: string; by: string | null }[];
}

interface ShiftRow {
  shift_id: string;
  event_type: string;
  device_id: string;
  vehicle_id: string | null;
  conductor: string | null;
  at: Date;
}

/** The phone compares conductor names this way too (Shift.normalizeName). */
const sameName = (a: string, b: string) => a.trim().toLowerCase() === b.trim().toLowerCase();

export async function uncollectedFares(pool: Pool, tz: string, q: Query) {
  // The days of /api/analytics/revenue, by the day the passenger boarded, so the figures belong to the same trips.
  const { rows: period } = await pool.query<{ from: string; to: string }>(
    `SELECT to_char((now() AT TIME ZONE $1)::date - $2::int, 'YYYY-MM-DD') AS "from",
            to_char((now() AT TIME ZONE $1)::date, 'YYYY-MM-DD') AS "to"`,
    [tz, q.days],
  );
  const { rows } = await pool.query<TripRow>(
    `SELECT t.trip_event_id, t.trip_id, t.device_id, t.vehicle_id, t.nfc_uid, t.fare_centavos AS fare,
            t.effective_at AS boarded_at, t.current_state AS state, t.written_off, t.recovered,
            made.payload->>'shiftId' AS shift_id,
            EXISTS (SELECT 1 FROM events s
                    WHERE s.trip_id = t.trip_id AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
                      AND s.event_type = 'card_state_changed' AND s.card_state IN ('ASSIGNED_PAID', 'RETURNED')) AS paid_normally,
            EXISTS (SELECT 1 FROM events s
                    WHERE s.trip_id = t.trip_id AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
                      AND s.event_type = 'card_state_changed' AND s.card_state = 'RETURNED_UNPAID') AS returned_unpaid,
            COALESCE(later.events, '[]') AS later
     FROM trip_status t
     JOIN events made ON made.event_id = t.trip_event_id
     LEFT JOIN LATERAL (
       SELECT json_agg(json_build_object('type', s.event_type, 'amount', s.payload->'amountCentavos',
                                         'at', s.effective_at, 'by', s.payload->>'actingConductor')
                       ORDER BY s.effective_at, s.local_seq, s.id) AS events
       FROM events s
       WHERE s.event_type IN ('fare_written_off', 'fare_recovered')
         AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
         AND (s.trip_id = t.trip_id OR (s.event_type = 'fare_written_off' AND s.trip_id IS NULL AND s.payload->>'tripId' = t.trip_id::text))
     ) later ON true
     WHERE t.effective_at >= ((now() AT TIME ZONE $1)::date - $2::int)::timestamp AT TIME ZONE $1
       AND ($3 = '' OR t.vehicle_id = $3)
       AND (NOT t.paid OR later.events IS NOT NULL)
     ORDER BY t.effective_at DESC, t.trip_event_id`,
    [tz, q.days, q.vehicle_id],
  );

  const shiftIds = [...new Set(rows.flatMap((r) => (r.shift_id ? [r.shift_id] : [])))];
  const { rows: shifts } = await pool.query<ShiftRow>(
    `SELECT payload->>'shiftId' AS shift_id, event_type, device_id, vehicle_id, payload->>'conductor' AS conductor, effective_at AS at
     FROM events
     WHERE event_type IN ('shift_started', 'shift_ended') AND payload->>'shiftId' = ANY($1)
     ORDER BY effective_at, id`,
    [shiftIds],
  );
  const byShift = new Map<string, ShiftRow[]>();
  for (const s of shifts) byShift.set(s.shift_id, [...(byShift.get(s.shift_id) ?? []), s]);

  const groups = Object.fromEntries(GROUPS.map((g) => [g, { trips: 0, cents: 0 }])) as Record<Group, { trips: number; cents: number }>;
  const leftOut = { trips: 0, cents: 0 };
  const conductors = new Set<string>();
  const trips = [];

  for (const t of rows) {
    const own = (byShift.get(t.shift_id ?? '') ?? []).filter(
      (s) => s.device_id === t.device_id || (s.vehicle_id !== null && s.vehicle_id === t.vehicle_id),
    );
    const started = own.find((s) => s.event_type === 'shift_started');
    const ended = own.find((s) => s.event_type === 'shift_ended');
    const conductor = (started ?? ended)?.conductor?.trim() || null;
    if (conductor && ![...conductors].some((c) => sameName(c, conductor))) conductors.add(conductor);
    if (q.conductor && !(conductor && sameName(conductor, q.conductor))) continue;

    const open = OPEN_STATES.includes(`'${t.state}'`) || t.state === 'RETURNED_UNPAID';
    let group: Group | null = null;
    if (t.paid_normally) group = null;
    else if (t.written_off) group = 'written_off';
    else if (t.recovered) group = 'paid_late';
    else if (!open) group = 'unaccounted';
    else if (ended) group = 'still_unpaid';
    else {
      leftOut.trips += 1;
      leftOut.cents += t.fare;
    }

    const latePayment = t.later.some((e) => e.type === 'fare_recovered');
    const flags: Flag[] = [];
    if (t.later.some((e) => Number(e.amount) !== t.fare)) flags.push('amount_mismatch');
    if (latePayment && t.written_off) flags.push('payment_and_write_off');
    if (latePayment && !t.returned_unpaid) flags.push('payment_without_unpaid_return');
    if (t.written_off && t.paid_normally) flags.push('written_off_but_paid');
    if (group === null && flags.length === 0) continue;

    if (group) {
      groups[group].trips += 1;
      groups[group].cents += t.fare;
    }
    const settledBy = { written_off: 'fare_written_off', paid_late: 'fare_recovered', still_unpaid: '', unaccounted: '' }[group ?? 'unaccounted'];
    const settled = t.later.find((e) => e.type === settledBy);
    trips.push({
      id: t.trip_event_id,
      trip_id: t.trip_id,
      group,
      flags,
      fare_cents: t.fare,
      /** What the later events said, when that differs from the fare. */
      event_cents: flags.includes('amount_mismatch') ? t.later.map((e) => Number(e.amount)) : [],
      boarded_at: t.boarded_at,
      /** When the fare was written off or paid late. */
      settled_at: settled ? new Date(settled.at) : null,
      settled_by: settled?.by ?? null,
      shift_id: t.shift_id,
      shift_started_at: started?.at ?? null,
      shift_ended_at: ended?.at ?? null,
      conductor,
      vehicle_id: t.vehicle_id,
      nfc_uid: t.nfc_uid,
      card_state: t.state,
    });
  }

  return {
    ...period[0],
    timezone: tz,
    groups,
    left_out: leftOut,
    conductors: [...conductors].sort((a, b) => a.localeCompare(b)),
    trips,
  };
}

const GROUP_NAMES: Record<Group, string> = {
  still_unpaid: 'Still unpaid', written_off: 'Written off', paid_late: 'Paid late', unaccounted: 'Unaccounted',
};
const FLAG_NAMES: Record<Flag, string> = {
  amount_mismatch: 'amount differs from the fare',
  payment_and_write_off: 'late payment and write-off both recorded, payment not counted',
  payment_without_unpaid_return: 'late payment without an unpaid return, not counted as one',
  written_off_but_paid: 'written off although marked paid',
};

export function registerUncollectedRoutes(app: Express, { pool, admin, tz }: { pool: Pool; admin: RequestHandler; tz: string }) {
  const read = async (req: Request, res: Response) => {
    const q = querySchema.safeParse(req.query);
    if (!q.success) {
      res.status(400).json({
        error: 'Invalid request',
        issues: q.error.issues.map((i) => ({ path: i.path.join('.'), message: i.message })),
      });
      return null;
    }
    return uncollectedFares(pool, tz, q.data);
  };

  app.get('/api/analytics/uncollected', admin, async (req, res) => {
    const report = await read(req, res);
    if (report) res.json(report);
  });

  app.get('/api/export/uncollected', admin, async (req, res) => {
    const report = await read(req, res);
    if (!report) return;
    const time = (d: Date | null) => csvText(d?.toISOString());
    const pesos = (cents: number) => (cents / 100).toFixed(2);
    const header = [
      'Group', 'Fare (PHP)', 'Boarded (UTC)', 'Written off or paid (UTC)', 'Recorded by', 'Conductor', 'Vehicle', 'Card UID',
      'Card state', 'Shift ID', 'Shift started (UTC)', 'Shift ended (UTC)', 'Trip ID', 'To check', 'Amount in later events (PHP)',
    ].join(',');
    const lines = report.trips.map((t) =>
      [
        csvText(t.group ? GROUP_NAMES[t.group] : 'None (to check)'), pesos(t.fare_cents), time(t.boarded_at), time(t.settled_at),
        csvText(t.settled_by), csvText(t.conductor), csvText(t.vehicle_id), csvText(t.nfc_uid), csvText(t.card_state),
        csvText(t.shift_id), time(t.shift_started_at), time(t.shift_ended_at), csvText(t.trip_id),
        csvText(t.flags.map((f) => FLAG_NAMES[f]).join('; ')), csvText(t.event_cents.map(pesos).join('; ')),
      ].join(','),
    );
    res.setHeader('Content-Type', 'text/csv; charset=utf-8');
    res.setHeader('Content-Disposition', 'attachment; filename="toms_uncollected_fares.csv"');
    res.setHeader('Access-Control-Expose-Headers', 'Content-Disposition');
    res.send('\uFEFF' + [header, ...lines].join('\r\n') + '\r\n');
  });
}
