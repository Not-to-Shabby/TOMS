import { randomUUID } from 'crypto';
import request from 'supertest';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import type { Pool } from 'pg';
import { createApp } from '../src/app';
import { adminToken, createTestDb, enrollDevice, TEST_JWT_SECRET } from './helpers';

// A trip belongs to the phone that made it and to that phone's vehicle. Events from anywhere else are stored, but
// they must not change the trip, its receipt or the money reports.

let pool: Pool;
let drop: () => Promise<void>;
let app: ReturnType<typeof createApp>;
let admin: string;
let bus1: string;
let bus1Spare: string;
let bus2: string;

const UID = '6FF1AD39';
let seq = 0;

beforeAll(async () => {
  ({ pool, drop } = await createTestDb());
  app = createApp({ pool, jwtSecret: TEST_JWT_SECRET });
  admin = await adminToken(pool, app);
});
afterAll(async () => drop());
beforeEach(async () => {
  await pool.query('TRUNCATE events, cards, devices, vehicles RESTART IDENTITY CASCADE');
  await pool.query("INSERT INTO vehicles (id, plate_number) VALUES ('BUS-1', 'AAA-111'), ('BUS-2', 'BBB-222')");
  bus1 = await enrollDevice(pool, 'phone-1', 'BUS-1');
  bus1Spare = await enrollDevice(pool, 'phone-1b', 'BUS-1');
  bus2 = await enrollDevice(pool, 'phone-2', 'BUS-2');
});

/** Sends one event as the phone behind [token] and expects the server to store it. */
async function send(token: string, type: string, payload: Record<string, unknown>, agoMs = 0) {
  const res = await request(app).post('/api/events').set('Authorization', `Bearer ${token}`).send({
    events: [{
      event_id: randomUUID(), device_id: token.split('.')[0], local_seq: ++seq, type,
      created_at_millis: Date.now() - agoMs, payload,
    }],
  });
  expect(res.body.accepted, JSON.stringify(res.body)).toHaveLength(1);
}

const board = (token: string, tripId: string, cardUuid: string, agoMs = 60_000, shiftId?: string) =>
  send(token, 'trip_created', {
    tripId, cardUuid, nfcUid: UID, boardingStopId: 's1', declaredDestinationStopId: 's2',
    computedFareCentavos: 1500, fareCentavos: 1500, discountCentavos: 0, fareVersion: 1, shiftId,
  }, agoMs);
const state = (token: string, tripId: string, cardUuid: string, to: string, agoMs = 0) =>
  send(token, 'card_state_changed', { nfcUid: UID, cardUuid, tripId, state: to }, agoMs);
const adjust = (token: string, type: string, tripId: string, cardUuid: string) =>
  send(token, type, { tripId, cardUuid, nfcUid: UID, amountCentavos: 1500, reason: 'test' });

async function trip(tripId: string) {
  return (await pool.query('SELECT current_state, paid, recovered, receipt_token FROM trip_status WHERE trip_id = $1', [tripId])).rows[0];
}
const scan = (cardUuid: string) => request(app).get(`/api/r/${cardUuid}`).set('Accept', 'application/json');

describe('a trip is settled only by its own phone or vehicle', () => {
  it('ignores a payment and a recovery sent by a phone on another vehicle, but keeps the events', async () => {
    const [id, card] = [randomUUID(), randomUUID()];
    await board(bus1, id, card);
    await state(bus2, id, card, 'ASSIGNED_PAID');
    await adjust(bus2, 'fare_recovered', id, card);

    expect(await trip(id)).toMatchObject({ current_state: 'ASSIGNED_UNPAID', paid: false, recovered: false });
    expect((await pool.query("SELECT count(*)::int AS n FROM events WHERE device_id = 'phone-2'")).rows[0].n).toBe(2);
  });

  it('counts a payment from the same phone, and from a replacement phone on the same vehicle', async () => {
    const [a, b, card] = [randomUUID(), randomUUID(), randomUUID()];
    await board(bus1, a, card);
    await state(bus1, a, card, 'ASSIGNED_PAID');
    await board(bus1, b, card);
    await state(bus1Spare, b, card, 'ASSIGNED_PAID');
    expect((await trip(a)).paid).toBe(true);
    expect((await trip(b)).paid).toBe(true);
  });

  it('counts a late payment from the same phone after it was moved to another vehicle', async () => {
    const [id, card] = [randomUUID(), randomUUID()];
    await board(bus1, id, card);
    await pool.query("UPDATE devices SET vehicle_id = 'BUS-2' WHERE device_id = 'phone-1'");
    await state(bus1, id, card, 'ASSIGNED_PAID');
    expect((await trip(id)).paid).toBe(true);
  });

  it('counts a payment from the same phone when it has no vehicle', async () => {
    const lone = await enrollDevice(pool, 'phone-x');
    const [id, card] = [randomUUID(), randomUUID()];
    await board(lone, id, card);
    await state(lone, id, card, 'ASSIGNED_PAID');
    expect((await trip(id)).paid).toBe(true);
  });

  it('does not let another vehicle hide an unaccounted fare, while the own vehicle still can settle it', async () => {
    const [id, card] = [randomUUID(), randomUUID()];
    await board(bus1, id, card, 60_000, 'shift-1');
    await state(bus1, id, card, 'LOST', 30_000);
    const report = async () =>
      (await request(app).get('/api/analytics/uncollected').set('Authorization', `Bearer ${admin}`)).body.trips
        .filter((t: { group: string }) => t.group === 'unaccounted').map((t: { shift_id: string }) => t.shift_id);

    await state(bus2, id, card, 'ASSIGNED_PAID');
    await adjust(bus2, 'fare_written_off', id, card);
    await adjust(bus2, 'fare_recovered', id, card);
    expect(await report()).toEqual(['shift-1']);

    await adjust(bus1Spare, 'fare_written_off', id, card);
    expect(await report()).toEqual([]);
  });
});

describe('the public card link and receipt', () => {
  it('stays on the own vehicle\'s trip when another vehicle\'s phone reports a newer one for the card', async () => {
    const [id, card] = [randomUUID(), randomUUID()];
    await pool.query("INSERT INTO cards (card_uuid, nfc_uid, vehicle_id) VALUES ($1, $2, 'BUS-1')", [card, UID]);
    await board(bus1, id, card);
    await board(bus2, randomUUID(), card, 0);
    expect((await scan(card)).body.receipt_token).toBe((await trip(id)).receipt_token);
  });

  it('lets a spare card follow whichever vehicle used it last', async () => {
    const [second, card] = [randomUUID(), randomUUID()];
    await pool.query('INSERT INTO cards (card_uuid, nfc_uid) VALUES ($1, $2)', [card, UID]);
    await board(bus1, randomUUID(), card);
    await board(bus2, second, card, 0);
    expect((await scan(card)).body.receipt_token).toBe((await trip(second)).receipt_token);
  });

  it('does not reopen an old receipt because another vehicle\'s phone reported a return', async () => {
    const [id, card] = [randomUUID(), randomUUID()];
    await board(bus1, id, card, 3 * 3_600_000);
    await state(bus1, id, card, 'RETURNED', 2 * 3_600_000);
    expect((await scan(card)).status).toBe(404);
    await state(bus2, id, card, 'RETURNED');
    expect((await scan(card)).status).toBe(404);
  });

  it('does not show the internal trip id', async () => {
    const [id, card] = [randomUUID(), randomUUID()];
    await board(bus1, id, card);
    const res = await request(app).get(`/api/receipt/${(await trip(id)).receipt_token}`);
    expect(res.status).toBe(200);
    expect(JSON.stringify(res.body)).not.toContain(id);
  });
});
