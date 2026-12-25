import type { Express, Request, RequestHandler, Response } from 'express';
import type { Pool } from 'pg';
import { z } from 'zod';
import { csvText, OPEN_STATES, OPEN_TRIP_WINDOW_HOURS } from './dashboard';

/**
 * How full the vehicles were over the past days.
 *
 * "Aboard" means what it means on the Fleet page (fleetStatus): the sum of passenger_count over trips whose card is
 * still out. So a trip counts from its trip_created event until the card_state_changed event that took the card out of
 * the passenger's hands (RETURNED, RETURNED_UNPAID, AVAILABLE or LOST), judged the way trip_status judges
 * current_state: same order, and only events from the trip's own phone or vehicle.
 *
 * A trip with no such event is cut off: it stops at the end of its shift or, when the shift's end is unknown, at the
 * end of the day it boarded. So is a trip whose end came later than the Fleet page would have counted it
 * (OPEN_TRIP_WINDOW_HOURS), for example a lost card found days after.
 */

const HOUR_MS = 3_600_000;
export const UNKNOWN_STOP = 'Unknown';

const occupancyQuery = z.object({
  days: z.coerce.number().refine((d) => [7, 14, 30].includes(d), { message: 'must be 7, 14 or 30' }).default(7),
  vehicle_id: z.string().trim().max(64).default(''),
});

interface TripRow {
  vehicle_id: string;
  max_capacity: number | null;
  passengers: number;
  started_at: Date;
  ended_at: Date | null;
  day_end: Date;
  device_id: string;
  shift_id: string | null;
  boarding: string | null;
  destination: string | null;
}

interface Stay {
  vehicleId: string;
  capacity: number | null;
  passengers: number;
  from: number;
  to: number;
}

/** A stretch of time during which the number aboard did not change. */
interface Stretch {
  from: number;
  to: number;
  aboard: number;
}

/** The number aboard over time. A card handed back at the very moment another goes out is never counted twice. */
export function stretches(stays: Pick<Stay, 'passengers' | 'from' | 'to'>[]): Stretch[] {
  const change = new Map<number, number>();
  for (const s of stays) {
    if (s.to <= s.from) continue;
    change.set(s.from, (change.get(s.from) ?? 0) + s.passengers);
    change.set(s.to, (change.get(s.to) ?? 0) - s.passengers);
  }
  const times = [...change.keys()].sort((a, b) => a - b);
  const out: Stretch[] = [];
  let aboard = 0;
  times.forEach((from, i) => {
    aboard += change.get(from)!;
    if (aboard > 0) out.push({ from, to: times[i + 1], aboard });
  });
  return out;
}

export async function occupancyHistory(pool: Pool, tz: string, days: number, vehicleId: string | null) {
  // The same days as /api/analytics/revenue: local dates from today minus `days`, up to today. One extra row at the
  // end closes the last hour.
  const { rows: ticks } = await pool.query<{ date: string; hour: number; at: Date; now: Date }>(
    `SELECT to_char(h, 'YYYY-MM-DD') AS date, extract(hour FROM h)::int AS hour, h AT TIME ZONE $1 AS at, now() AS now
     FROM generate_series(((now() AT TIME ZONE $1)::date - $2::int)::timestamp,
                          (now() AT TIME ZONE $1)::date + interval '1 day', interval '1 hour') AS h
     ORDER BY h`,
    [tz, days],
  );
  const now = ticks[0].now.getTime();
  const hours = ticks.slice(0, -1).map((t, i) => ({
    date: t.date, hour: t.hour, from: t.at.getTime(), to: Math.min(ticks[i + 1].at.getTime(), now),
  }));
  const windowStart = hours[0].from;
  // A trip that boarded before the first midnight may still have been aboard after it.
  const since = new Date(windowStart - OPEN_TRIP_WINDOW_HOURS * HOUR_MS);

  const { rows } = await pool.query<TripRow>(
    `SELECT t.vehicle_id, v.max_capacity, t.passenger_count AS passengers, t.effective_at AS started_at, t.device_id,
            ended.effective_at AS ended_at,
            ((t.effective_at AT TIME ZONE $1)::date + 1)::timestamp AT TIME ZONE $1 AS day_end,
            made.payload->>'shiftId' AS shift_id,
            sb.name AS boarding, COALESCE(sa.name, CASE WHEN t.actual_destination_stop_id IS NULL THEN sd.name END) AS destination
     FROM trip_status t
     JOIN events made ON made.event_id = t.trip_event_id
     LEFT JOIN vehicles v ON v.id = t.vehicle_id
     LEFT JOIN stop_labels sb ON sb.stop_id = t.boarding_stop_id
     LEFT JOIN stop_labels sd ON sd.stop_id = t.declared_destination_stop_id
     LEFT JOIN stop_labels sa ON sa.stop_id = t.actual_destination_stop_id
     LEFT JOIN LATERAL (
       SELECT s.effective_at
       FROM events s
       WHERE s.trip_id = t.trip_id
         AND (s.device_id = t.device_id OR s.vehicle_id = t.vehicle_id)
         AND s.event_type = 'card_state_changed' AND s.card_state NOT IN ${OPEN_STATES}
         AND NOT EXISTS (
           SELECT 1 FROM events o
           WHERE o.trip_id = t.trip_id
             AND (o.device_id = t.device_id OR o.vehicle_id = t.vehicle_id)
             AND o.event_type = 'card_state_changed' AND o.card_state IN ${OPEN_STATES}
             AND (o.occurred_at, o.local_seq, o.id) > (s.occurred_at, s.local_seq, s.id)
         )
       ORDER BY s.occurred_at, s.local_seq, s.id
       LIMIT 1
     ) ended ON true
     WHERE t.vehicle_id IS NOT NULL AND ($2::text IS NULL OR t.vehicle_id = $2)
       AND t.effective_at >= $3 AND t.effective_at <= $4`,
    [tz, vehicleId, since, new Date(now)],
  );

  const { rows: shiftEnds } = await pool.query<{ shift_id: string; device_id: string; vehicle_id: string | null; at: Date }>(
    `SELECT payload->>'shiftId' AS shift_id, device_id, vehicle_id, effective_at AS at
     FROM events
     WHERE event_type = 'shift_ended' AND payload->>'shiftId' IS NOT NULL AND effective_at >= $1
     ORDER BY effective_at`,
    [since],
  );
  const endsOfShift = new Map<string, typeof shiftEnds>();
  for (const e of shiftEnds) endsOfShift.set(e.shift_id, [...(endsOfShift.get(e.shift_id) ?? []), e]);

  const stays: Stay[] = [];
  const stops = new Map<string, { boardings: number; alightings: number }>();
  const atStop = (name: string | null) => {
    const key = name ?? UNKNOWN_STOP;
    if (!stops.has(key)) stops.set(key, { boardings: 0, alightings: 0 });
    return stops.get(key)!;
  };
  const totals = { trips: 0, passengers: 0, cut_off_trips: 0, cut_off_passengers: 0 };

  for (const t of rows) {
    const from = t.started_at.getTime();
    const limit = from + OPEN_TRIP_WINDOW_HOURS * HOUR_MS;
    const shiftEnd = (endsOfShift.get(t.shift_id ?? '') ?? []).find(
      (e) => (e.device_id === t.device_id || e.vehicle_id === t.vehicle_id) && e.at.getTime() >= from,
    );
    const recorded = t.ended_at !== null && t.ended_at.getTime() <= limit;
    const end = recorded ? t.ended_at! : shiftEnd?.at ?? t.day_end;
    const to = Math.min(Math.max(end.getTime(), from), limit);
    const cutOff = !recorded && to <= now;

    stays.push({ vehicleId: t.vehicle_id, capacity: t.max_capacity, passengers: t.passengers, from, to: Math.min(to, now) });
    if (from >= windowStart) {
      totals.trips += 1;
      totals.passengers += t.passengers;
      atStop(t.boarding).boardings += t.passengers;
      if (cutOff) {
        totals.cut_off_trips += 1;
        totals.cut_off_passengers += t.passengers;
      }
    }
    if (recorded && to >= windowStart) atStop(t.destination).alightings += t.passengers;
  }

  // Passenger-time and the highest count per hour, for the chosen vehicles together.
  const load = hours.map(() => ({ time: 0, highest: 0 }));
  const eachHour = (list: Stretch[], visit: (hour: number, ms: number, aboard: number) => void) => {
    let i = 0;
    for (const s of list) {
      while (i < hours.length && hours[i].to <= s.from) i += 1;
      for (let k = i; k < hours.length && hours[k].from < s.to; k += 1) {
        const ms = Math.min(s.to, hours[k].to) - Math.max(s.from, hours[k].from);
        if (ms > 0) visit(k, ms, s.aboard);
      }
    }
  };
  eachHour(stretches(stays), (k, ms, aboard) => {
    load[k].time += ms * aboard;
    load[k].highest = Math.max(load[k].highest, aboard);
  });
  const daysWithTrips = [...new Set(hours.filter((_, k) => load[k].highest > 0).map((h) => h.date))];

  // Averaged over time and over the days that had passengers, so a day the vehicle stood still does not pull it down.
  const byHour = Array.from({ length: 24 }, (_, hour) => {
    let time = 0;
    let watched = 0;
    let highest = 0;
    hours.forEach((h, k) => {
      if (h.hour !== hour || h.to <= h.from || !daysWithTrips.includes(h.date)) return;
      time += load[k].time;
      watched += h.to - h.from;
      highest = Math.max(highest, load[k].highest);
    });
    // null: this hour has not happened yet on any of those days.
    return { hour, average: watched > 0 ? Math.round((time / watched) * 10) / 10 : null, highest: watched > 0 ? highest : null };
  });

  // Full is judged per vehicle, then added up, against the capacity the vehicle has now (older ones are not kept).
  const fullMs = new Map(daysWithTrips.map((d) => [d, 0]));
  const byVehicle = new Map<string, Stay[]>();
  for (const s of stays) byVehicle.set(s.vehicleId, [...(byVehicle.get(s.vehicleId) ?? []), s]);
  for (const list of byVehicle.values()) {
    const capacity = list[0].capacity;
    if (capacity === null) continue;
    eachHour(stretches(list).filter((s) => s.aboard >= capacity), (k, ms) => {
      fullMs.set(hours[k].date, (fullMs.get(hours[k].date) ?? 0) + ms);
    });
  }

  return {
    from: hours[0].date,
    to: hours[hours.length - 1].date,
    timezone: tz,
    vehicle_id: vehicleId,
    days_with_trips: daysWithTrips.length,
    ...totals,
    hours: byHour,
    stops: [...stops]
      .map(([stop, n]) => ({ stop, ...n }))
      .sort((a, b) => b.boardings + b.alightings - (a.boardings + a.alightings) || a.stop.localeCompare(b.stop)),
    full_bus: [...fullMs].map(([date, ms]) => ({ date, minutes: Math.round(ms / 60_000) })),
  };
}

export function registerOccupancyRoutes(
  app: Express,
  { pool, admin, tz }: { pool: Pool; admin: RequestHandler; tz: string },
) {
  const read = async (req: Request, res: Response) => {
    const q = occupancyQuery.safeParse(req.query);
    if (!q.success) {
      res.status(400).json({
        error: 'Invalid request',
        issues: q.error.issues.map((i) => ({ path: i.path.join('.'), message: i.message })),
      });
      return null;
    }
    return occupancyHistory(pool, tz, q.data.days, q.data.vehicle_id || null);
  };

  app.get('/api/analytics/occupancy', admin, async (req, res) => {
    const history = await read(req, res);
    if (history) res.json(history);
  });

  app.get('/api/export/occupancy', admin, async (req, res) => {
    const history = await read(req, res);
    if (!history) return;
    const lines = history.hours.map((h) =>
      [
        history.from, history.to, csvText(history.vehicle_id ?? 'All vehicles'),
        `${String(h.hour).padStart(2, '0')}:00`, h.average ?? '', h.highest ?? '',
      ].join(','),
    );
    const header = ['From', 'To', 'Vehicle', `Hour (${tz})`, 'Average aboard', 'Highest aboard'].join(',');
    res.setHeader('Content-Type', 'text/csv; charset=utf-8');
    res.setHeader('Content-Disposition', 'attachment; filename="toms_hourly_occupancy.csv"');
    res.setHeader('Access-Control-Expose-Headers', 'Content-Disposition');
    res.send('\uFEFF' + [header, ...lines].join('\r\n') + '\r\n');
  });
}
