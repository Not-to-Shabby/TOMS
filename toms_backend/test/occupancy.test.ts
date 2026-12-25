import { randomUUID } from 'crypto';
import request from 'supertest';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import type { Pool } from 'pg';
import { createApp } from '../src/app';
import { stretches } from '../src/occupancy';
import { adminToken, createTestDb, enrollDevice, TEST_JWT_SECRET } from './helpers';

let pool: Pool;
let drop: () => Promise<void>;
let app: ReturnType<typeof createApp>;
let admin: string;
let bus1: string;
let bus1Spare: string;
let bus2: string;
let seq = 0;

beforeAll(async () => {
  ({ pool, drop } = await createTestDb());
  app = createApp({ pool, jwtSecret: TEST_JWT_SECRET }); // reports in Asia/Manila
  admin = await adminToken(pool, app);
});
afterAll(async () => drop());
beforeEach(async () => {
  await pool.query('TRUNCATE events, devices, vehicles, routes, removed_stops RESTART IDENTITY CASCADE');
  await pool.query("INSERT INTO vehicles (id, plate_number, max_capacity) VALUES ('BUS-1', 'AAA-111', 5), ('BUS-2', 'BBB-222', 5)");
  await pool.query("INSERT INTO routes (name) VALUES ('Made-up route')");
  await pool.query(
    `INSERT INTO route_stops (route_id, name, lat, lon, stop_order) VALUES (1, 'Market', 8.2, 124.2, 1), (1, 'Pier', 8.3, 124.3, 2)`,
  );
  bus1 = await enrollDevice(pool, 'phone-1', 'BUS-1');
  bus1Spare = await enrollDevice(pool, 'phone-1b', 'BUS-1');
  bus2 = await enrollDevice(pool, 'phone-2', 'BUS-2');
});

/** A clock time in Manila (UTC+8) so many days ago, in milliseconds. */
function manila(daysAgo: number, hour: number, minute = 0): number {
  const local = new Date(Date.now() + 8 * 3_600_000);
  return Date.UTC(local.getUTCFullYear(), local.getUTCMonth(), local.getUTCDate() - daysAgo, hour - 8, minute);
}
const dateOf = (daysAgo: number) => new Date(manila(daysAgo, 12)).toISOString().slice(0, 10);

/** Sends one event through the real upload, as the phone behind [token]. */
async function send(token: string, type: string, at: number, payload: Record<string, unknown>) {
  const res = await request(app).post('/api/events').set('Authorization', `Bearer ${token}`).send({
    events: [{ event_id: randomUUID(), device_id: token.split('.')[0], local_seq: ++seq, type, created_at_millis: at, payload }],
  });
  expect(res.body.accepted, JSON.stringify(res.body)).toHaveLength(1);
}

interface Trip { tripId: string; cardUuid: string }
async function board(token: string, at: number, o: { people?: number; shiftId?: string; from?: string; to?: string; actual?: string } = {}): Promise<Trip> {
  const trip = { tripId: randomUUID(), cardUuid: randomUUID() };
  await send(token, 'trip_created', at, {
    ...trip, nfcUid: 'AABBCCDD', boardingStopId: o.from ?? '1', declaredDestinationStopId: o.to ?? '2',
    actualDestinationStopId: o.actual ?? null, computedFareCentavos: 1500, fareCentavos: 1500, discountCentavos: 0,
    fareVersion: 1, passengerCount: o.people ?? 1, shiftId: o.shiftId,
  });
  return trip;
}
const card = (token: string, trip: Trip, at: number, state: string) =>
  send(token, 'card_state_changed', at, { ...trip, nfcUid: 'AABBCCDD', state });

const get = (path: string) => request(app).get(path).set('Authorization', `Bearer ${admin}`);
async function history(query = '') {
  const res = await get(`/api/analytics/occupancy?days=7${query}`);
  expect(res.status, JSON.stringify(res.body)).toBe(200);
  return res.body;
}

describe('access and input', () => {
  it.each(['/api/analytics/occupancy', '/api/export/occupancy'])('%s is for admins only', async (path) => {
    expect((await request(app).get(path)).status).toBe(401);
    expect((await request(app).get(path).set('Authorization', `Bearer ${bus1}`)).status).toBe(401);
    expect((await get(path)).status).toBe(200);
  });

  it('takes 7, 14 or 30 days and nothing else', async () => {
    for (const d of [7, 14, 30]) expect((await get(`/api/analytics/occupancy?days=${d}`)).status).toBe(200);
    for (const d of ['0', '8', '365', 'x']) expect((await get(`/api/analytics/occupancy?days=${d}`)).status, d).toBe(400);
  });

  it('is empty, not broken, with no trips', async () => {
    const h = await history();
    expect(h).toMatchObject({ trips: 0, passengers: 0, cut_off_trips: 0, days_with_trips: 0, stops: [], full_bus: [] });
    expect(h.hours).toHaveLength(24);
  });
});

describe('passengers aboard', () => {
  it('adds up overlapping trips, and averages over the time in the hour', async () => {
    const a = await board(bus1, manila(1, 8, 0));
    const b = await board(bus1, manila(1, 8, 30));
    await card(bus1, a, manila(1, 8, 20), 'ASSIGNED_PAID'); // paying does not end a trip
    await card(bus1, a, manila(1, 8, 45), 'RETURNED');
    await card(bus1, b, manila(1, 9, 30), 'RETURNED');
    const { hours } = await history();
    // 8:00-8:30 one, 8:30-8:45 two, 8:45-9:00 one: 75 passenger-minutes in 60.
    expect(hours[8]).toEqual({ hour: 8, average: 1.3, highest: 2 });
    expect(hours[9]).toEqual({ hour: 9, average: 0.5, highest: 1 });
    expect(hours[7]).toEqual({ hour: 7, average: 0, highest: 0 });
  });

  it('counts every passenger of a group on one card', async () => {
    const t = await board(bus1, manila(1, 8), { people: 4 });
    await card(bus1, t, manila(1, 9), 'RETURNED');
    const h = await history();
    expect(h.hours[8]).toMatchObject({ average: 4, highest: 4 });
    expect(h).toMatchObject({ trips: 1, passengers: 4 });
  });

  it.each(['RETURNED', 'RETURNED_UNPAID', 'AVAILABLE', 'LOST'])('stops at %s, and stays stopped when the card is freed later', async (state) => {
    const t = await board(bus1, manila(1, 8));
    await card(bus1, t, manila(1, 9), state);
    await card(bus1, t, manila(1, 11), 'AVAILABLE');
    const h = await history();
    expect(h.hours[8].highest).toBe(1);
    expect(h.hours[9].highest).toBe(0);
    expect(h.cut_off_trips).toBe(0);
  });

  it('averages over the days that had passengers', async () => {
    for (const [day, people] of [[1, 2], [3, 4]]) {
      const t = await board(bus1, manila(day, 8), { people });
      await card(bus1, t, manila(day, 9), 'RETURNED');
    }
    const h = await history();
    expect(h.days_with_trips).toBe(2);
    expect(h.hours[8]).toMatchObject({ average: 3, highest: 4 });
  });

  it('agrees with the Fleet page about who is aboard now', async () => {
    const now = Date.now();
    await board(bus1, now - 2_000, { people: 3 });
    const back = await board(bus1, now - 2_000, { people: 2 });
    await card(bus1, back, now - 1_000, 'RETURNED');
    const fleet = (await get('/api/fleet/status')).body.find((v: { vehicle_id: string }) => v.vehicle_id === 'BUS-1');
    expect(fleet.occupancy_now).toBe(3);
    const h = await history();
    expect(Math.max(...h.hours.map((x: { highest: number | null }) => x.highest ?? 0))).toBe(5);
    expect(h.cut_off_trips).toBe(0); // still aboard is not cut off
  });

  it('can be filtered to one vehicle', async () => {
    for (const [phone, people] of [[bus1, 2], [bus2, 3]] as const) {
      const t = await board(phone, manila(1, 8), { people });
      await card(phone, t, manila(1, 9), 'RETURNED');
    }
    expect((await history()).hours[8].highest).toBe(5);
    expect((await history('&vehicle_id=BUS-2')).hours[8].highest).toBe(3);
    expect((await history('&vehicle_id=BUS-9')).trips).toBe(0);
  });
});

describe('a trip with no end event', () => {
  it('stops at the end of its shift', async () => {
    const shiftId = randomUUID();
    await board(bus1, manila(1, 8), { people: 2, shiftId });
    await send(bus1, 'shift_ended', manila(1, 10), { shiftId });
    const h = await history();
    expect(h.hours[9].highest).toBe(2);
    expect(h.hours[10].highest).toBe(0);
    expect(h).toMatchObject({ cut_off_trips: 1, cut_off_passengers: 2 });
  });

  it('stops at the end of the local day when the shift end is unknown', async () => {
    await board(bus1, manila(2, 22));
    const h = await history();
    expect(h.hours[23].highest).toBe(1);
    expect(h.hours[0].highest).toBe(0);
    expect(h.days_with_trips).toBe(1);
    expect(h.cut_off_trips).toBe(1);
  });

  it('ignores a shift end sent by another vehicle', async () => {
    const shiftId = randomUUID();
    await board(bus1, manila(1, 8), { shiftId });
    await send(bus2, 'shift_ended', manila(1, 10), { shiftId });
    expect((await history()).hours[10].highest).toBe(1);
  });

  it('is cut off the same way when its end comes more than 24 hours later', async () => {
    const t = await board(bus1, manila(4, 8));
    await card(bus1, t, manila(1, 8), 'RETURNED');
    const h = await history();
    expect(h.days_with_trips).toBe(1);
    expect(h.cut_off_trips).toBe(1);
    expect(h.stops).toEqual([{ stop: 'Market', boardings: 1, alightings: 0 }]);
  });

  it('is not counted as getting off anywhere', async () => {
    await board(bus1, manila(1, 8));
    expect((await history()).stops).toEqual([{ stop: 'Market', boardings: 1, alightings: 0 }]);
  });
});

describe('time zone', () => {
  it('splits a trip over local midnight, not over midnight UTC (8 AM in Manila)', async () => {
    const t = await board(bus1, manila(2, 23, 30), { people: 5 });
    await card(bus1, t, manila(1, 0, 30), 'RETURNED');
    const h = await history();
    expect(h.full_bus).toEqual([{ date: dateOf(2), minutes: 30 }, { date: dateOf(1), minutes: 30 }]);
    expect(h.hours[23].highest).toBe(5);
    expect(h.hours[0].highest).toBe(5);

    await pool.query('TRUNCATE events');
    const m = await board(bus1, manila(1, 7, 30), { people: 5 });
    await card(bus1, m, manila(1, 8, 30), 'RETURNED');
    expect((await history()).full_bus).toEqual([{ date: dateOf(1), minutes: 60 }]);
  });

  it('covers today and the days before it in the report time zone', async () => {
    // At any hour, today in at least one of these two zones is not today in UTC.
    for (const [tz, offset] of [['Pacific/Kiritimati', 14], ['Etc/GMT+12', -12]] as const) {
      const other = createApp({ pool, jwtSecret: TEST_JWT_SECRET, reportTimezone: tz });
      const res = await request(other).get('/api/analytics/occupancy').set('Authorization', `Bearer ${admin}`);
      const local = (daysAgo: number) => new Date(Date.now() + offset * 3_600_000 - daysAgo * 86_400_000).toISOString().slice(0, 10);
      expect([res.body.from, res.body.to], tz).toEqual([local(7), local(0)]);
    }
  });

  it('covers the same days as the revenue analytics', async () => {
    for (const day of [7, 8]) {
      const t = await board(bus1, manila(day, 12));
      await card(bus1, t, manila(day, 13), 'RETURNED');
    }
    const revenue = (await get('/api/analytics/revenue?days=7')).body;
    const h = await history();
    expect(revenue.map((d: { date: string }) => d.date)).toEqual([dateOf(7)]);
    expect(h.from).toBe(dateOf(7));
    expect(h.trips).toBe(1);
  });
});

describe('which events end a trip', () => {
  it('accepts a return from a replacement phone on the same vehicle', async () => {
    const t = await board(bus1, manila(1, 8));
    await card(bus1Spare, t, manila(1, 9), 'RETURNED');
    const h = await history();
    expect(h.hours[9].highest).toBe(0);
    expect(h.cut_off_trips).toBe(0);
  });

  it("ignores another vehicle's event for the trip", async () => {
    const t = await board(bus1, manila(1, 8));
    await card(bus2, t, manila(1, 9), 'RETURNED');
    await card(bus1, t, manila(1, 11), 'RETURNED');
    const h = await history();
    expect(h.hours[10].highest).toBe(1);
    expect(h.hours[11].highest).toBe(0);
  });
});

describe('stops', () => {
  it('counts passengers by stop name, using the actual destination, removed stops and Unknown', async () => {
    const a = await board(bus1, manila(1, 8), { people: 2 });
    await card(bus1, a, manila(1, 9), 'RETURNED');
    const b = await board(bus1, manila(1, 8), { from: 's1', to: '2', actual: '1' });
    await card(bus1, b, manila(1, 9), 'RETURNED');
    await pool.query('DELETE FROM route_stops WHERE id = 2');
    expect((await history()).stops).toEqual([
      { stop: 'Market', boardings: 2, alightings: 1 },
      { stop: 'Pier', boardings: 0, alightings: 2 },
      { stop: 'Unknown', boardings: 1, alightings: 0 },
    ]);
  });
});

describe('full bus time', () => {
  it('counts minutes at or above capacity, per vehicle and not for the fleet together', async () => {
    const a = await board(bus1, manila(1, 8, 0), { people: 4 });
    const b = await board(bus1, manila(1, 8, 10), { people: 1 }); // 5 of 5 from here
    await card(bus1, a, manila(1, 8, 25), 'RETURNED');
    await card(bus1, b, manila(1, 9, 0), 'RETURNED');
    const other = await board(bus2, manila(1, 8, 0), { people: 4 }); // more than 5 with BUS-1, but BUS-2 is not full
    await card(bus2, other, manila(1, 10, 0), 'RETURNED');
    expect((await history()).full_bus).toEqual([{ date: dateOf(1), minutes: 15 }]);
    expect((await history('&vehicle_id=BUS-2')).full_bus).toEqual([{ date: dateOf(1), minutes: 0 }]);
  });
});

describe('CSV', () => {
  it('has one row per hour with the same figures', async () => {
    const t = await board(bus1, manila(1, 8), { people: 2 });
    await card(bus1, t, manila(1, 8, 30), 'RETURNED');
    const res = await get('/api/export/occupancy?days=7&vehicle_id=BUS-1');
    const lines = res.text.replace('\uFEFF', '').trim().split('\r\n');
    expect(res.headers['content-type']).toContain('text/csv');
    expect(lines[0]).toBe('From,To,Vehicle,Hour (Asia/Manila),Average aboard,Highest aboard');
    expect(lines).toHaveLength(25);
    expect(lines[9]).toBe(`${dateOf(7)},${dateOf(0)},"BUS-1",08:00,1,2`);
  });
});

describe('stretches', () => {
  it('does not count a card handed over at the same moment twice', () => {
    expect(stretches([{ passengers: 2, from: 0, to: 10 }, { passengers: 3, from: 10, to: 20 }])).toEqual([
      { from: 0, to: 10, aboard: 2 },
      { from: 10, to: 20, aboard: 3 },
    ]);
  });
});
