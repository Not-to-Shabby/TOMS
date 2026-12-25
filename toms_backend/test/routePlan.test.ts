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
let device: string;
let routeId: number;
let pathId: number;

interface Point { id?: number; kind: 'stop' | 'shape'; name?: string; lat: number; lon: number; radius_m?: number }
interface PathBody { id: number; revision: string; points: Point[]; schedule: unknown }

const auth = () => ({ Authorization: `Bearer ${admin}` });
const plan = async () => (await request(app).get(`/api/routes/${routeId}/plan`).set(auth())).body;
const put = (paths: PathBody[], confirm?: boolean) =>
  request(app).put(`/api/routes/${routeId}/plan`).set(auth()).send({ paths, confirm });
const config = async () => (await request(app).get('/api/device/config').set('Authorization', `Bearer ${device}`)).body;
const stopRow = async (id: number) => (await pool.query('SELECT * FROM route_stops WHERE id = $1', [id])).rows[0];

/** The path as the page would send it back, after [change] edited its points. */
async function edited(change: (points: Point[]) => Point[] = (p) => p, id = pathId): Promise<PathBody> {
  const p = (await plan()).paths.find((x: { id: number }) => x.id === id);
  return { id, revision: p.revision, points: change(p.points), schedule: p.schedule };
}

async function addPath(name: string, stops: string[]): Promise<number> {
  const id = (await pool.query('INSERT INTO route_paths (route_id, name) VALUES ($1, $2) RETURNING id', [routeId, name])).rows[0].id;
  for (const [i, s] of stops.entries()) {
    await pool.query(
      'INSERT INTO route_stops (route_id, path_id, name, lat, lon, stop_order, radius_m) VALUES ($1,$2,$3,$4,124.2,$5,120)',
      [routeId, id, s, 8.2 + i * 0.01, i],
    );
  }
  return id;
}

let seq = 0;
async function tripBetween(from: number, to: number) {
  const tripId = randomUUID();
  const cardUuid = randomUUID();
  const res = await request(app).post('/api/events').set('Authorization', `Bearer ${device}`).send({
    events: [{
      event_id: randomUUID(), device_id: 'dev-1', local_seq: ++seq, type: 'trip_created', created_at_millis: Date.now(),
      payload: {
        tripId, cardUuid, nfcUid: '6FF1AD39', boardingStopId: String(from), declaredDestinationStopId: String(to),
        computedFareCentavos: 1500, fareCentavos: 1500, discountCentavos: 0, fareVersion: 1,
      },
    }],
  });
  expect(res.body.accepted).toHaveLength(1);
  return { tripId, cardUuid };
}

beforeAll(async () => {
  ({ pool, drop } = await createTestDb());
  app = createApp({ pool, jwtSecret: TEST_JWT_SECRET });
});
afterAll(async () => drop());
beforeEach(async () => {
  await pool.query('TRUNCATE admins, conductors, devices, vehicles, events, routes, fare_matrices, removed_stops RESTART IDENTITY CASCADE');
  admin = await adminToken(pool, app);
  routeId = (await pool.query("INSERT INTO routes (name) VALUES ('Tibanga - Pala-o') RETURNING id")).rows[0].id;
  pathId = await addPath('Primary', ['Tibanga', 'Saray', 'Pala-o']);
  await pool.query("INSERT INTO fare_matrices (route_id, base_fare, per_km_fare) VALUES ($1, 15, 2.5)", [routeId]);
  await pool.query("INSERT INTO vehicles (id, plate_number, assigned_route_id) VALUES ('v1', 'AAA', $1)", [routeId]);
  device = await enrollDevice(pool, 'dev-1', 'v1');
});

describe('saving a route', () => {
  it('needs an admin', async () => {
    expect((await request(app).get(`/api/routes/${routeId}/plan`)).status).toBe(401);
    expect((await request(app).put(`/api/routes/${routeId}/plan`).send({})).status).toBe(401);
    expect((await request(app).put(`/api/routes/${routeId}/plan`).set('Authorization', `Bearer ${device}`).send({})).status).toBe(401);
  });

  it('keeps every stop id and sends the phones exactly the same config when nothing changed', async () => {
    const before = await plan();
    const phone = await config();
    const res = await put([await edited()]);
    expect(res.status).toBe(200);
    expect(res.body).toEqual(before);
    expect(await config()).toEqual(phone);
    expect((await pool.query('SELECT count(*)::int AS n FROM removed_stops')).rows[0].n).toBe(0);
  });

  it('keeps ids through a rename, a move, a new radius and a new order, and gives only the added stop a new one', async () => {
    const [a, b, c] = (await plan()).paths[0].points;
    const res = await put([await edited(() => [
      { ...c, name: 'Pala-o Market' },
      { ...a, lat: 8.25, radius_m: 200 },
      { kind: 'stop', name: 'New', lat: 8.3, lon: 124.3 },
      b,
    ])]);
    expect(res.status).toBe(200);
    const after = res.body.paths[0].points;
    expect([after[0].id, after[1].id, after[3].id]).toEqual([c.id, a.id, b.id]);
    expect([a.id, b.id, c.id]).not.toContain(after[2].id);
    expect(await stopRow(a.id)).toMatchObject({ lat: 8.25, radius_m: 200, stop_order: 1 });
    expect((await config()).stops.map((s: { name: string }) => s.name)).toEqual(['Pala-o Market', 'Tibanga', 'New', 'Saray']);
  });

  it('leaves paths that were not sent alone', async () => {
    const other = await addPath('Inbound', ['X', 'Y']);
    const before = (await plan()).paths[1];
    await put([await edited((p) => p.slice(0, 2))]);
    expect((await plan()).paths[1]).toEqual(before);
    expect(before.id).toBe(other);
  });

  it('saves and clears the schedule with the path', async () => {
    const body = await edited();
    const on = await put([{ ...body, schedule: { active_days: 'fri, mon', start_time: '05:30', end_time: '21:00' } }]);
    expect(on.body.paths[0].schedule).toEqual({ active_days: 'mon,fri', start_time: '05:30', end_time: '21:00' });
    const off = await put([{ ...(await edited()), schedule: null }]);
    expect(off.body.paths[0].schedule).toBeNull();
  });
});

describe('all or nothing', () => {
  it('changes nothing when a write fails part way', async () => {
    const second = await addPath('Inbound', ['X', 'Y']);
    const before = await plan();
    // The second path is written after the first, so the first one's changes are already made when this fails.
    await pool.query(`CREATE FUNCTION refuse_boom() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'boom'; END $$`);
    await pool.query(`CREATE TRIGGER boom BEFORE INSERT ON route_stops FOR EACH ROW WHEN (NEW.name = 'Boom') EXECUTE FUNCTION refuse_boom()`);
    try {
      const first = await edited((p) => [{ ...p[0], name: 'Renamed' }, p[2]]);
      const bad = await edited((p) => [...p, { kind: 'stop', name: 'Boom', lat: 8, lon: 124 }], second);
      expect((await put([{ ...first, schedule: { active_days: 'mon', start_time: '01:00', end_time: '02:00' } }, bad])).status).toBe(500);
    } finally {
      await pool.query('DROP TRIGGER boom ON route_stops; DROP FUNCTION refuse_boom()');
    }
    expect(await plan()).toEqual(before);
    expect((await pool.query('SELECT count(*)::int AS n FROM removed_stops')).rows[0].n).toBe(0);
  });

  it('changes nothing when one of two paths is not valid', async () => {
    const second = await addPath('Inbound', ['X', 'Y']);
    const before = await plan();
    const res = await put([await edited((p) => [{ ...p[0], name: 'Renamed' }, p[1], p[2]]), await edited((p) => p.slice(0, 1), second)]);
    expect(res.status).toBe(400);
    expect(res.body.error).toBe('Path "Inbound" needs at least two stops.');
    expect(await plan()).toEqual(before);
  });

  it('refuses an edit that started before someone else saved', async () => {
    const mine = await edited((p) => [{ ...p[0], name: 'Mine' }, p[1], p[2]]);
    const theirs = await edited((p) => [{ ...p[0], name: 'Theirs' }, p[1], p[2]]);
    expect((await put([theirs])).status).toBe(200);
    const res = await put([mine]);
    expect(res.status).toBe(409);
    expect(res.body.stale).toBe(true);
    expect((await plan()).paths[0].points[0].name).toBe('Theirs');
  });

  it('lets only one of two saves that arrive together through', async () => {
    const a = await edited((p) => [{ ...p[0], name: 'A' }, p[1], p[2]]);
    const b = await edited((p) => [{ ...p[0], name: 'B' }, p[1], p[2]]);
    const statuses = (await Promise.all([put([a]), put([b])])).map((r) => r.status).sort();
    expect(statuses).toEqual([200, 409]);
  });
});

describe('what is refused', () => {
  it('a stop without a name, naming which one', async () => {
    const res = await put([await edited((p) => [p[0], { ...p[1], name: '   ' }, p[2]])]);
    expect(res.status).toBe(400);
    expect(res.body.error).toBe('Path "Primary": stop 2 needs a name.');
  });

  it('fewer than two stops, however many shaping points there are', async () => {
    const shape: Point = { kind: 'shape', lat: 8.21, lon: 124.21 };
    expect((await put([await edited((p) => [p[0], shape, shape])])).body.error).toMatch(/at least two stops/);
    expect((await put([await edited(() => [])])).body.error).toMatch(/at least two stops/);
  });

  it('but a new path may still be empty', async () => {
    const empty = await addPath('Empty', []);
    expect((await put([await edited(undefined, empty)])).status).toBe(200);
  });

  it('a bad position, a bad schedule, the same path twice and an unknown route', async () => {
    expect((await put([await edited((p) => [{ ...p[0], lat: 91 }, p[1]])])).status).toBe(400);
    for (const s of [
      { active_days: '', start_time: '05:00', end_time: '06:00' },
      { active_days: 'mon,funday', start_time: '05:00', end_time: '06:00' },
      { active_days: 'mon', start_time: '25:00', end_time: '06:00' },
    ]) expect((await put([{ ...(await edited()), schedule: s }])).status).toBe(400);
    const p = await edited();
    expect((await put([p, p])).status).toBe(400);
    expect((await request(app).put('/api/routes/9999/plan').set(auth()).send({ paths: [p] })).status).toBe(404);
  });

  it("another route's stop or path, a repeated stop, and turning a stop into a shaping point", async () => {
    const mine = await edited();
    const main = routeId;
    routeId = (await pool.query("INSERT INTO routes (name) VALUES ('Other') RETURNING id")).rows[0].id;
    const foreignPath = await addPath('Foreign', ['F1', 'F2']);
    const foreign = await edited(undefined, foreignPath);
    routeId = main;

    expect((await put([foreign])).status).toBe(409);
    expect((await put([{ ...mine, points: [...mine.points, foreign.points[0]] }])).status).toBe(400);
    expect((await put([{ ...mine, points: [mine.points[0], mine.points[0]] }])).status).toBe(400);
    expect((await put([{ ...mine, points: [{ ...mine.points[0], kind: 'shape' }, mine.points[1], mine.points[2]] }])).status).toBe(400);
    expect((await stopRow(foreign.points[0].id!)).name).toBe('F1');
  });
});

describe('shaping points', () => {
  it('are saved in order and change nothing for the phones', async () => {
    const phone = await config();
    const shape: Point = { kind: 'shape', name: 'ignored', lat: 8.205, lon: 124.21 };
    const res = await put([await edited((p) => [p[0], shape, p[1], p[2]])]);
    expect(res.body.paths[0].points.map((p: Point) => p.kind)).toEqual(['stop', 'shape', 'stop', 'stop']);
    expect(res.body.paths[0].points[1].name).toBe('');
    expect(await config()).toEqual(phone);
    const old = await request(app).get(`/api/routes/${routeId}/paths`).set(auth());
    expect(old.body[0].stops).toHaveLength(3);
  });

  it('never make a path the one the phones use', async () => {
    await pool.query('DELETE FROM route_stops');
    await pool.query("INSERT INTO route_stops (route_id, path_id, kind, name, lat, lon, stop_order) VALUES ($1, $2, 'shape', '', 8, 124, 0)", [routeId, pathId]);
    const second = await addPath('Inbound', ['X', 'Y']);
    expect((await plan()).phone_path_id).toBe(second);
    expect((await config()).stops.map((s: { name: string }) => s.name)).toEqual(['X', 'Y']);
  });

  it('leave nothing behind for reports when removed', async () => {
    await put([await edited((p) => [p[0], { kind: 'shape', lat: 8.2, lon: 124.2 }, p[1], p[2]])]);
    await put([await edited((p) => p.filter((x) => x.kind === 'stop'))]);
    expect((await pool.query('SELECT count(*)::int AS n FROM removed_stops')).rows[0].n).toBe(0);
  });
});

describe('which path the phones use', () => {
  it('is reported, and is the one the phones are sent', async () => {
    await addPath('Inbound', ['X', 'Y']);
    const p = await plan();
    expect(p.phone_path_id).toBe(pathId);
    const sent = (await config()).stops.map((s: { id: string }) => Number(s.id));
    expect(sent).toEqual(p.paths[0].points.map((x: Point) => x.id));
  });

  it('is none, with the older stops counted, when only path-less stops exist', async () => {
    await pool.query('UPDATE route_stops SET path_id = NULL');
    const p = await plan();
    expect([p.phone_path_id, p.pathless_stops]).toEqual([null, 3]);
    expect((await config()).stops).toHaveLength(3);
  });
});

describe('stops that trips refer to', () => {
  const names = async (cardUuid: string, tripId: string) => {
    const token = (await pool.query('SELECT receipt_token FROM trip_status WHERE trip_id = $1', [tripId])).rows[0].receipt_token;
    const receipt = (await request(app).get(`/api/receipt/${token}`)).body;
    const log = (await request(app).get('/api/audit/logs').set(auth())).body.logs[0];
    const card = (await request(app).get(`/api/cards/${cardUuid}/trips`).set(auth())).body.trips[0];
    const [head, row] = (await request(app).get('/api/export/audit').set(auth())).text.replace('\uFEFF', '').split('\r\n').map((l) => l.split(','));
    return {
      receipt: [receipt.boarding_stop, receipt.destination_stop],
      log: [log.boarding_stop_name, log.declared_destination_stop_name],
      card: card && [card.boarding_stop_name, card.declared_destination_stop_name],
      csv: ['Boarding stop', 'Boarding stop name', 'Declared destination name'].map((h) => row[head.indexOf(h)]),
    };
  };

  it('asks before removing one, says how many trips, and changes nothing until confirmed', async () => {
    const [a, , c] = (await plan()).paths[0].points;
    await tripBetween(a.id, c.id);
    await tripBetween(a.id, c.id);
    const before = await plan();
    const without = await edited((p) => p.slice(1));
    const res = await put([without]);
    expect(res.status).toBe(409);
    expect(res.body.stops_in_use).toEqual([{ id: a.id, name: 'Tibanga', trips: 2, open_trips: 2 }]);
    expect(await plan()).toEqual(before);
    expect((await put([without], true)).status).toBe(200);
  });

  it('does not ask about a removed stop nobody used', async () => {
    const [a, , c] = (await plan()).paths[0].points;
    await tripBetween(a.id, c.id);
    expect((await put([await edited((p) => [p[0], p[2]])])).status).toBe(200);
  });

  it('keep their names on the receipt, audit log, export and card history after the stop is removed', async () => {
    const [a, , c] = (await plan()).paths[0].points;
    const { cardUuid, tripId } = await tripBetween(a.id, c.id);
    await pool.query('INSERT INTO cards (card_uuid, nfc_uid) VALUES ($1, $2)', [cardUuid, '6FF1AD39']);
    const before = await names(cardUuid, tripId);
    expect(before).toEqual({
      receipt: ['Tibanga', 'Pala-o'], log: ['Tibanga', 'Pala-o'], card: ['Tibanga', 'Pala-o'],
      csv: [`"${a.id}"`, '"Tibanga"', '"Pala-o"'],
    });
    await put([await edited((p) => p.slice(1))], true);
    expect(await names(cardUuid, tripId)).toEqual(before);
    await pool.query('DELETE FROM cards');
  });

  it('keep their names when the whole route is deleted, and the trip still counts', async () => {
    const [a, , c] = (await plan()).paths[0].points;
    await tripBetween(a.id, c.id);
    expect((await request(app).delete(`/api/routes/${routeId}`).set(auth())).status).toBe(200);
    const log = (await request(app).get('/api/audit/logs').set(auth())).body;
    expect(log.metadata.total).toBe(1);
    expect(log.logs[0].boarding_stop_name).toBe('Tibanga');
  });

  it('show an id nobody has a name for as it is, instead of dropping the trip', async () => {
    const { tripId } = await tripBetween(987654, 987655);
    const token = (await pool.query('SELECT receipt_token FROM trip_status WHERE trip_id = $1', [tripId])).rows[0].receipt_token;
    expect((await request(app).get(`/api/receipt/${token}`)).body.boarding_stop).toBe('987654');
    expect((await request(app).get('/api/audit/logs').set(auth())).body.logs[0].boarding_stop_name).toBeNull();
  });

  it('name the destination in the live feed', async () => {
    const sent: { event: string; payload: any }[] = [];
    const live = createApp({ pool, jwtSecret: TEST_JWT_SECRET, emit: (event, payload) => sent.push({ event, payload }) });
    const main = app;
    app = live;
    const [a, , c] = (await plan()).paths[0].points;
    await tripBetween(a.id, c.id);
    app = main;
    expect(sent.find((e) => e.event === 'new_event')!.payload.destination_stop_name).toBe('Pala-o');
  });
});

describe('the older stops endpoint', () => {
  const stops = [{ name: 'One', lat: 8, lon: 124 }, { name: 'Two', lat: 8.1, lon: 124 }];
  const post = (r: number, p: number) => request(app).post(`/api/routes/${r}/paths/${p}/stops`).set(auth()).send(stops);

  it('fills a new path, and refuses to replace the stops of one that has some', async () => {
    const empty = await addPath('New', []);
    expect((await post(routeId, empty)).status).toBe(200);
    const before = await plan();
    expect((await post(routeId, empty)).status).toBe(409);
    expect((await post(routeId, pathId)).status).toBe(409);
    expect((await post(routeId + 1, empty)).status).toBe(404);
    expect(await plan()).toEqual(before);
  });
});
