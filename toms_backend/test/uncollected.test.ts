import { randomUUID } from 'crypto';
import request from 'supertest';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import type { Pool } from 'pg';
import { createApp } from '../src/app';
import { adminToken, createTestDb, enrollDevice, TEST_JWT_SECRET } from './helpers';

let pool: Pool;
let drop: () => Promise<void>;
let app: ReturnType<typeof createApp>;
let admin: string;
let bus1: string;
let bus1Spare: string;
let bus2: string;
let seq = 0;

const UID = 'AABBCCDD';
const HOUR = 3_600_000;

beforeAll(async () => {
  ({ pool, drop } = await createTestDb());
  app = createApp({ pool, jwtSecret: TEST_JWT_SECRET }); // reports in Asia/Manila
  admin = await adminToken(pool, app);
});
afterAll(async () => drop());
beforeEach(async () => {
  await pool.query('TRUNCATE events, devices, vehicles RESTART IDENTITY CASCADE');
  await pool.query("INSERT INTO vehicles (id, plate_number) VALUES ('BUS-1', 'AAA-111'), ('BUS-2', 'BBB-222')");
  bus1 = await enrollDevice(pool, 'phone-1', 'BUS-1');
  bus1Spare = await enrollDevice(pool, 'phone-1b', 'BUS-1');
  bus2 = await enrollDevice(pool, 'phone-2', 'BUS-2');
});

/** A clock time in Manila (UTC+8) so many days ago, in milliseconds. */
function manila(daysAgo: number, hour: number, minute = 0): number {
  const local = new Date(Date.now() + 8 * HOUR);
  return Date.UTC(local.getUTCFullYear(), local.getUTCMonth(), local.getUTCDate() - daysAgo, hour - 8, minute);
}
const YESTERDAY = () => manila(1, 9);
const dateOf = (daysAgo: number) => new Date(manila(daysAgo, 12)).toISOString().slice(0, 10);

const item = (token: string, type: string, at: number, payload: Record<string, unknown>) => ({
  event_id: randomUUID(), device_id: token.split('.')[0], local_seq: ++seq, type, created_at_millis: at, payload,
});
async function upload(token: string, events: unknown[]) {
  const res = await request(app).post('/api/events').set('Authorization', `Bearer ${token}`).send({ events });
  expect(res.body.rejected, JSON.stringify(res.body)).toEqual([]);
  return res.body;
}
const send = (token: string, type: string, at: number, payload: Record<string, unknown>) => upload(token, [item(token, type, at, payload)]);

const startShift = async (token = bus1, conductor = 'Demo Ana', at = YESTERDAY() - HOUR) => {
  const shiftId = randomUUID();
  await send(token, 'shift_started', at, { shiftId, conductor, vehicleId: 'v', routeId: 'r' });
  return shiftId;
};
const endShift = (shiftId: string, token = bus1, at = YESTERDAY() + 8 * HOUR) =>
  send(token, 'shift_ended', at, { shiftId, conductor: 'Demo Ana', endedBy: 'Demo Ana' });

interface Trip { tripId: string; cardUuid: string; at: number }
async function board(shiftId: string | undefined, o: { token?: string; fare?: number; at?: number } = {}): Promise<Trip> {
  const { token = bus1, fare = 1500, at = YESTERDAY() } = o;
  const trip = { tripId: randomUUID(), cardUuid: randomUUID() };
  await send(token, 'trip_created', at, {
    ...trip, nfcUid: UID, boardingStopId: 's1', declaredDestinationStopId: 's2', computedFareCentavos: fare,
    fareCentavos: fare, discountCentavos: 0, fareVersion: 1, shiftId,
  });
  return { ...trip, at };
}
let step = 0;
const card = (t: Trip, state: string, token = bus1) =>
  send(token, 'card_state_changed', t.at + ++step * 1000, { tripId: t.tripId, cardUuid: t.cardUuid, nfcUid: UID, state });
const adjustment = (t: Trip, amount: number) => ({
  tripId: t.tripId, cardUuid: t.cardUuid, nfcUid: UID, amountCentavos: amount, reason: 'made up', shiftId: 'any',
  shiftConductor: 'Demo Ana', actingConductor: 'Demo Ana',
});
const writeOff = (t: Trip, amount = 1500, token = bus1) => send(token, 'fare_written_off', t.at + ++step * 1000, adjustment(t, amount));
const payLate = (t: Trip, amount = 1500, token = bus1) => send(token, 'fare_recovered', t.at + ++step * 1000, adjustment(t, amount));

/** What the phone sends for "Paid now": the card came back unpaid, was paid, and is free again. */
async function paidNow(t: Trip) {
  await card(t, 'RETURNED_UNPAID');
  await payLate(t);
  await card(t, 'AVAILABLE');
}

const get = (path: string) => request(app).get(path).set('Authorization', `Bearer ${admin}`);
async function report(query = '') {
  const res = await get(`/api/analytics/uncollected?days=7${query}`);
  expect(res.status, JSON.stringify(res.body)).toBe(200);
  return res.body;
}
/** Trip counts per group, and the group and flags of one trip. */
const counts = (r: any) => Object.fromEntries(Object.entries(r.groups).map(([g, v]: any) => [g, v.trips]));
const find = (r: any, t: Trip) => r.trips.find((x: any) => x.trip_id === t.tripId);
const revenue = async () => (await get('/api/analytics/revenue?days=7')).body as { date: string; total_revenue: number; total_payments: number }[];

describe('access and input', () => {
  it.each(['/api/analytics/uncollected', '/api/export/uncollected'])('%s is for admins only', async (path) => {
    expect((await request(app).get(path)).status).toBe(401);
    expect((await request(app).get(path).set('Authorization', `Bearer ${bus1}`)).status).toBe(401);
    expect((await get(path)).status).toBe(200);
  });

  it('takes 7, 14 or 30 days and nothing else', async () => {
    for (const d of [7, 14, 30]) expect((await get(`/api/analytics/uncollected?days=${d}`)).status).toBe(200);
    for (const d of ['0', '8', '365', 'x']) expect((await get(`/api/analytics/uncollected?days=${d}`)).status, d).toBe(400);
  });
});

describe('the four groups', () => {
  it('puts each trip in its group with its own amount, and leaves collected fares out', async () => {
    const shift = await startShift();
    const out = await board(shift, { fare: 1000 });
    const cameBack = await board(shift, { fare: 1100 });
    await card(cameBack, 'RETURNED_UNPAID');
    const off = await board(shift, { fare: 2000 });
    await writeOff(off, 2000);
    await card(off, 'AVAILABLE');
    const late = await board(shift, { fare: 1500 });
    await paidNow(late);
    const lost = await board(shift, { fare: 4000 });
    await card(lost, 'LOST');
    const cleared = await board(shift, { fare: 5000 });
    await card(cleared, 'RETURNED_UNPAID');
    await card(cleared, 'AVAILABLE');
    const paid = await board(shift, { fare: 9000 });
    await card(paid, 'ASSIGNED_PAID');
    const paidThenLost = await board(shift, { fare: 9100 });
    await card(paidThenLost, 'ASSIGNED_PAID');
    await card(paidThenLost, 'LOST');
    await endShift(shift);

    const r = await report();
    expect(r.groups).toEqual({
      still_unpaid: { trips: 2, cents: 2100 },
      written_off: { trips: 1, cents: 2000 },
      paid_late: { trips: 1, cents: 1500 },
      unaccounted: { trips: 2, cents: 9000 },
    });
    expect(r.trips).toHaveLength(6);
    expect(r.trips.every((t: any) => t.flags.length === 0)).toBe(true);
    expect(find(r, out).group).toBe('still_unpaid');
    expect(find(r, late)).toMatchObject({
      group: 'paid_late', conductor: 'Demo Ana', vehicle_id: 'BUS-1', nfc_uid: UID, shift_id: shift, fare_cents: 1500, settled_by: 'Demo Ana',
    });
    expect(find(r, late).settled_at).not.toBeNull();
    expect(r.left_out).toEqual({ trips: 0, cents: 0 });
  });

  it('leaves unpaid trips of an open shift out and counts them apart, but shows a lost card at once', async () => {
    const shift = await startShift();
    const out = await board(shift);
    const cameBack = await board(shift, { fare: 700 });
    await card(cameBack, 'RETURNED_UNPAID');
    const lost = await board(shift);
    await card(lost, 'LOST');
    let r = await report();
    expect(counts(r)).toEqual({ still_unpaid: 0, written_off: 0, paid_late: 0, unaccounted: 1 });
    expect(r.left_out).toEqual({ trips: 2, cents: 2200 });
    expect(find(r, out)).toBeUndefined();

    await endShift(shift);
    r = await report();
    expect(counts(r).still_unpaid).toBe(2);
    expect(r.left_out.trips).toBe(0);
  });

  it('counts a trip with no shift among those left out, because nothing says its shift ended', async () => {
    await board(undefined);
    expect((await report()).left_out.trips).toBe(1);
  });

  it('moves a trip carried into the next shift to the group of what happened there', async () => {
    const first = await startShift();
    const t = await board(first);
    await endShift(first);
    expect(find(await report(), t).group).toBe('still_unpaid');
    await startShift(bus1, 'Demo Ben', YESTERDAY() + 9 * HOUR);
    await paidNow(t);
    expect(find(await report(), t)).toMatchObject({ group: 'paid_late', shift_id: first, conductor: 'Demo Ana' });
  });
});

describe('order of precedence', () => {
  it('a write-off is final: a later payment does not move the trip or add revenue, and is flagged', async () => {
    const shift = await startShift();
    const t = await board(shift);
    await card(t, 'RETURNED_UNPAID');
    await writeOff(t);
    await card(t, 'AVAILABLE');
    await payLate(t);
    const r = await report();
    expect(counts(r)).toEqual({ still_unpaid: 0, written_off: 1, paid_late: 0, unaccounted: 0 });
    expect(find(r, t).flags).toEqual(['payment_and_write_off']);
    expect((await revenue()).at(-1)).toMatchObject({ total_revenue: 0, total_payments: 0 });
  });

  it('a late payment for a card that never came back unpaid is flagged and adds no revenue', async () => {
    const shift = await startShift();
    const t = await board(shift);
    await card(t, 'ASSIGNED_UNPAID'); // a card event, but not an unpaid return
    await payLate(t);
    let r = await report();
    // The shift is open, so the trip is in no group yet, but the record is shown.
    expect(find(r, t)).toMatchObject({ group: null, flags: ['payment_without_unpaid_return'] });
    expect(r.left_out.trips).toBe(1);
    await endShift(shift);
    r = await report();
    expect(find(r, t)).toMatchObject({ group: 'still_unpaid', flags: ['payment_without_unpaid_return'] });
    expect((await revenue()).at(-1)!.total_revenue).toBe(0);
    const [{ receipt_token }] = (await pool.query('SELECT receipt_token FROM trip_status')).rows;
    expect((await request(app).get(`/api/receipt/${receipt_token}`)).body).toMatchObject({ status: 'UNPAID', fare_recovered: false });
  });

  it('a fare marked paid stays collected; a late payment or write-off beside it is flagged and not added', async () => {
    const shift = await startShift();
    const t = await board(shift);
    await card(t, 'ASSIGNED_PAID');
    await payLate(t);
    await writeOff(t);
    const r = await report();
    expect(counts(r)).toEqual({ still_unpaid: 0, written_off: 0, paid_late: 0, unaccounted: 0 });
    expect(find(r, t)).toMatchObject({ group: null, flags: ['payment_and_write_off', 'payment_without_unpaid_return', 'written_off_but_paid'] });
    expect((await revenue()).at(-1)).toMatchObject({ total_revenue: 15, total_payments: 1 });
  });
});

describe('whose events count', () => {
  it("ignores another vehicle's payment, write-off and shift end, and accepts a replacement phone's", async () => {
    const shift = await startShift();
    const t = await board(shift);
    await card(t, 'RETURNED_UNPAID');
    await payLate(t, 100, bus2); // another amount too, which must not flag this trip
    await writeOff(t, 100, bus2);
    await endShift(shift, bus2);
    let r = await report();
    expect(find(r, t)).toBeUndefined();
    expect(r.left_out.trips).toBe(1);

    await endShift(shift, bus1Spare);
    r = await report();
    expect(find(r, t)).toMatchObject({ group: 'still_unpaid', flags: [] });
    await payLate(t, 1500, bus1Spare);
    expect(find(await report(), t).group).toBe('paid_late');
  });
});

describe('amounts', () => {
  it('uses the fare of the trip, not the amount sent later, and flags the difference', async () => {
    const shift = await startShift();
    const late = await board(shift, { fare: 1500 });
    await card(late, 'RETURNED_UNPAID');
    await payLate(late, 99_900);
    const off = await board(shift, { fare: 2000 });
    await writeOff(off, 100);
    const r = await report();
    expect(r.groups.paid_late.cents).toBe(1500);
    expect(r.groups.written_off.cents).toBe(2000);
    expect(find(r, late)).toMatchObject({ flags: ['amount_mismatch'], event_cents: [99_900] });
    expect(find(r, off)).toMatchObject({ flags: ['amount_mismatch'], event_cents: [100] });
    expect((await revenue()).at(-1)!.total_revenue).toBe(15);
  });
});

describe('late payments in the revenue', () => {
  it('are counted once, however often the payment is uploaded or recorded', async () => {
    const shift = await startShift();
    const t = await board(shift);
    await card(t, 'RETURNED_UNPAID');
    const payment = item(bus1, 'fare_recovered', t.at + 60_000, adjustment(t, 1500));
    await upload(bus1, [payment]);
    expect((await upload(bus1, [payment])).duplicates).toHaveLength(1);
    await payLate(t);
    expect((await report()).groups.paid_late).toEqual({ trips: 1, cents: 1500 });
    expect((await revenue()).at(-1)).toMatchObject({ total_revenue: 15, total_payments: 1 });
  });

  it('are counted on the day the passenger boarded, not the day of the payment', async () => {
    const shift = await startShift(bus1, 'Demo Ana', manila(3, 20));
    const t = await board(shift, { at: manila(3, 23, 30) });
    await send(bus1, 'card_state_changed', manila(2, 0, 30), { tripId: t.tripId, cardUuid: t.cardUuid, nfcUid: UID, state: 'RETURNED_UNPAID' });
    await send(bus1, 'fare_recovered', manila(2, 0, 40), adjustment(t, 1500));
    expect((await revenue()).map((d) => [d.date, d.total_revenue])).toEqual([[dateOf(3), 15]]);
  });
});

describe('period and filters', () => {
  it('starts at local midnight, not midnight UTC, like the revenue', async () => {
    const shift = await startShift(bus1, 'Demo Ana', manila(9, 5));
    const inside = await board(shift, { at: manila(7, 0, 10) }); // still the day before in UTC
    const outside = await board(shift, { at: manila(8, 23, 50) });
    await card(inside, 'LOST');
    await card(outside, 'LOST');
    const r = await report();
    expect(r).toMatchObject({ from: dateOf(7), to: dateOf(0), timezone: 'Asia/Manila' });
    expect(r.trips.map((t: any) => t.trip_id)).toEqual([inside.tripId]);
    expect((await get('/api/analytics/uncollected?days=14')).body.trips).toHaveLength(2);
  });

  it('filters by vehicle and by conductor, ignoring capitals', async () => {
    const a = await board(await startShift(bus1, 'Demo Ana'));
    await card(a, 'LOST');
    const b = await board(await startShift(bus2, 'Demo Ben'), { token: bus2 });
    await card(b, 'LOST', bus2);
    const ids = async (query: string) => (await report(query)).trips.map((t: any) => t.trip_id);
    expect(await ids('')).toHaveLength(2);
    expect(await ids('&vehicle_id=BUS-2')).toEqual([b.tripId]);
    expect(await ids('&conductor=demo%20ana')).toEqual([a.tripId]);
    expect(await ids('&conductor=nobody')).toEqual([]);
    expect((await report('&conductor=nobody')).conductors).toEqual(['Demo Ana', 'Demo Ben']);
  });

  it('finds an old write-off that names its trip only in the payload', async () => {
    const t = await board(await startShift());
    await writeOff(t);
    await pool.query("UPDATE events SET trip_id = NULL WHERE event_type = 'fare_written_off'");
    expect(find(await report(), t).group).toBe('written_off');
  });

  it('links to an audit search that finds the trip', async () => {
    const t = await board(await startShift());
    await card(t, 'LOST');
    expect((await get(`/api/audit/logs?search=${t.tripId}`)).body.metadata.total).toBe(2);
  });
});

describe('CSV', () => {
  it('has one row per trip with the same filter', async () => {
    const t = await board(await startShift(), { fare: 1234 });
    await card(t, 'RETURNED_UNPAID');
    await payLate(t, 100);
    const res = await get('/api/export/uncollected?days=7&vehicle_id=BUS-1');
    const lines = res.text.replace('\uFEFF', '').trim().split('\r\n');
    expect(lines).toHaveLength(2);
    expect(lines[0].split(',')).toHaveLength(lines[1].split(',').length);
    expect(lines[1]).toContain('"Paid late",12.34,');
    expect(lines[1]).toContain(`"${t.tripId}","amount differs from the fare","1.00"`);
    expect((await get('/api/export/uncollected?days=7&vehicle_id=BUS-2')).text.trim().split('\r\n')).toHaveLength(1);
  });
});
