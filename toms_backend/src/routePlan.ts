import crypto from 'crypto';
import type { Express, Request, RequestHandler, Response } from 'express';
import type { Pool, PoolClient } from 'pg';
import { z } from 'zod';
import { inTransaction } from './cards';
import { OPEN_STATES, OPEN_TRIP_WINDOW_HOURS } from './dashboard';

/**
 * A route as the Route Builder edits it: its paths, each with its points in order and an optional schedule. The whole
 * edit is saved in one transaction. Rows are updated, added and removed by id, because trips store stop ids: a stop
 * that is only moved, renamed or reordered must keep the id it had.
 */

const DAYS = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'];
const TIME = /^([01]\d|2[0-3]):[0-5]\d$/;

const pointSchema = z.object({
  /** Missing for a point that is not saved yet. */
  id: z.number().int().positive().optional(),
  kind: z.enum(['stop', 'shape']),
  name: z.string().trim().max(100).default(''),
  lat: z.number().min(-90).max(90),
  lon: z.number().min(-180).max(180),
  radius_m: z.number().int().min(1).max(10_000).default(100),
});

const scheduleSchema = z.object({
  active_days: z
    .string()
    .transform((s) => s.split(',').map((d) => d.trim()).filter(Boolean))
    .refine((d) => d.length > 0 && d.every((x) => DAYS.includes(x)), 'Pick at least one day for the schedule.')
    .transform((d) => DAYS.filter((x) => d.includes(x)).join(',')),
  start_time: z.string().regex(TIME, 'The start time must look like 05:30.'),
  end_time: z.string().regex(TIME, 'The end time must look like 21:00.'),
});

const planSchema = z.object({
  paths: z
    .array(
      z.object({
        id: z.number().int().positive(),
        /** From the read the edit started from. A different one now means someone else saved in between. */
        revision: z.string().min(1).max(64),
        points: z.array(pointSchema).max(500),
        schedule: scheduleSchema.nullable(),
      }),
    )
    .min(1)
    .max(50),
  /** The admin has seen which stops with trips are being removed and wants to go ahead. */
  confirm: z.boolean().optional(),
});

type PlanBody = z.infer<typeof planSchema>;

/** A refusal the person can act on. */
class PlanError extends Error {
  constructor(
    readonly status: number,
    message: string,
    readonly extra: Record<string, unknown> = {},
  ) {
    super(message);
  }
}

/**
 * The one path the phones are sent: the lowest id that has any stop. Null when no path has one (the phones then get
 * the older stops saved without a path). GET /api/device/config and the Route Builder both ask here, so they agree.
 */
export async function phonePathId(db: Pool | PoolClient, routeId: number): Promise<number | null> {
  const { rows } = await db.query(
    `SELECT p.id FROM route_paths p
     WHERE p.route_id = $1 AND EXISTS (SELECT 1 FROM route_stops s WHERE s.path_id = p.id AND s.kind = 'stop')
     ORDER BY p.id LIMIT 1`,
    [routeId],
  );
  return (rows[0]?.id as number | undefined) ?? null;
}

async function readPlan(db: Pool | PoolClient, routeId: number) {
  const route = (await db.query('SELECT id, name FROM routes WHERE id = $1', [routeId])).rows[0];
  if (!route) return null;
  const paths = (await db.query('SELECT id, name, color FROM route_paths WHERE route_id = $1 ORDER BY id', [routeId])).rows;
  const points = (
    await db.query(
      `SELECT id, path_id, kind, name, lat, lon, radius_m FROM route_stops
       WHERE route_id = $1 ORDER BY path_id, stop_order, id`,
      [routeId],
    )
  ).rows;
  const schedules = (
    await db.query('SELECT path_id, active_days, start_time, end_time FROM route_schedules WHERE route_id = $1 ORDER BY id', [routeId])
  ).rows;

  return {
    route,
    phone_path_id: await phonePathId(db, routeId),
    /** Stops from before paths existed. The phones use them only while no path has a stop. */
    pathless_stops: points.filter((p) => p.path_id === null).length,
    paths: paths.map((p): PathPlan => {
      const own = points.filter((x) => x.path_id === p.id).map(({ path_id: _, ...x }) => x);
      const s = schedules.find((x) => x.path_id === p.id);
      const schedule = s ? { active_days: s.active_days, start_time: s.start_time, end_time: s.end_time } : null;
      const revision = crypto.createHash('sha256').update(JSON.stringify([own, schedule])).digest('hex').slice(0, 16);
      return { id: p.id, name: p.name, color: p.color, revision, schedule, points: own };
    }),
  };
}

type PathPlan = {
  id: number;
  name: string;
  color: string;
  revision: string;
  schedule: { active_days: string; start_time: string; end_time: string } | null;
  points: { id: number; kind: string; name: string; lat: number; lon: number; radius_m: number }[];
};
type Plan = NonNullable<Awaited<ReturnType<typeof readPlan>>>;

/** Everything that can be wrong with the edit itself, checked before anything is written. */
function checkPath(path: PlanBody['paths'][number], before: Plan['paths'][number] | undefined): void {
  if (!before) throw new PlanError(409, 'One of these paths no longer exists. Reload the route and try again.', { stale: true });
  const where = `Path "${before.name}"`;
  if (before.revision !== path.revision) {
    throw new PlanError(409, `${where} was changed by someone else since you opened it. Reload the route to see their version.`, { stale: true });
  }

  const known = new Map(before.points.map((p) => [p.id, p.kind]));
  const seen = new Set<number>();
  for (const p of path.points) {
    if (p.id === undefined) continue;
    if (known.get(p.id) !== p.kind || seen.has(p.id)) throw new PlanError(400, `${where} has a point that does not belong to it.`);
    seen.add(p.id);
  }

  const stops = path.points.filter((p) => p.kind === 'stop');
  const unnamed = stops.findIndex((s) => s.name === '');
  if (unnamed !== -1) throw new PlanError(400, `${where}: stop ${unnamed + 1} needs a name.`);
  // A path that was never filled in may stay empty. Anything else needs a start and an end, or the phones refuse it.
  const neverUsed = path.points.length === 0 && before.points.length === 0;
  if (stops.length < 2 && !neverUsed) throw new PlanError(400, `${where} needs at least two stops.`);
}

/** Stops this edit removes that trips refer to, with how many of those passengers may still be aboard. */
async function removedStopsInUse(client: PoolClient, body: PlanBody, plan: Plan) {
  const removed = body.paths.flatMap((path) => {
    const kept = new Set(path.points.map((p) => p.id));
    const before = plan.paths.find((p) => p.id === path.id)!;
    return before.points.filter((p) => p.kind === 'stop' && !kept.has(p.id));
  });
  if (removed.length === 0) return [];
  const { rows } = await client.query(
    `SELECT x.id, count(*)::int AS trips,
            count(*) FILTER (WHERE t.current_state IN ${OPEN_STATES}
                               AND t.effective_at > now() - interval '${OPEN_TRIP_WINDOW_HOURS} hours')::int AS open_trips
     FROM unnest($1::text[]) AS x(id)
     JOIN trip_status t ON x.id IN (t.boarding_stop_id, t.declared_destination_stop_id, t.actual_destination_stop_id)
     GROUP BY x.id`,
    [removed.map((r) => String(r.id))],
  );
  return removed.flatMap((r) => {
    const use = rows.find((x) => x.id === String(r.id));
    return use ? [{ id: r.id, name: r.name, trips: use.trips, open_trips: use.open_trips }] : [];
  });
}

async function writePath(client: PoolClient, routeId: number, path: PlanBody['paths'][number]): Promise<void> {
  const kept = path.points.flatMap((p) => (p.id === undefined ? [] : [p.id]));
  await client.query('DELETE FROM route_stops WHERE path_id = $1 AND id <> ALL($2::int[])', [path.id, kept]);
  for (const [order, p] of path.points.entries()) {
    const name = p.kind === 'stop' ? p.name : '';
    if (p.id !== undefined) {
      await client.query(
        'UPDATE route_stops SET name = $2, lat = $3, lon = $4, radius_m = $5, stop_order = $6 WHERE id = $1',
        [p.id, name, p.lat, p.lon, p.radius_m, order],
      );
    } else {
      await client.query(
        `INSERT INTO route_stops (route_id, path_id, kind, name, lat, lon, radius_m, stop_order)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8)`,
        [routeId, path.id, p.kind, name, p.lat, p.lon, p.radius_m, order],
      );
    }
  }
  await client.query('DELETE FROM route_schedules WHERE path_id = $1', [path.id]);
  if (path.schedule) {
    await client.query(
      'INSERT INTO route_schedules (route_id, path_id, active_days, start_time, end_time) VALUES ($1, $2, $3, $4, $5)',
      [routeId, path.id, path.schedule.active_days, path.schedule.start_time, path.schedule.end_time],
    );
  }
}

export function registerRoutePlanRoutes(app: Express, { pool, admin }: { pool: Pool; admin: RequestHandler }) {
  const routeIdOf = (req: Request) => z.coerce.number().int().positive().safeParse(req.params.id).data;

  app.get('/api/routes/:id/plan', admin, async (req: Request, res: Response) => {
    const routeId = routeIdOf(req);
    const plan = routeId ? await readPlan(pool, routeId) : null;
    if (!plan) return void res.status(404).json({ error: 'Route not found' });
    res.json(plan);
  });

  // Saves the edited paths of a route: all of them, or none. Paths that are not in the body are left alone.
  app.put('/api/routes/:id/plan', admin, async (req: Request, res: Response) => {
    const routeId = routeIdOf(req);
    if (!routeId) return void res.status(404).json({ error: 'Route not found' });
    const parsed = planSchema.safeParse(req.body);
    if (!parsed.success) {
      const issues = parsed.error.issues.map((i) => ({ path: i.path.join('.'), message: i.message }));
      return void res.status(400).json({ error: `The route was not saved. ${issues[0].message}`, issues });
    }
    const body = parsed.data;
    if (new Set(body.paths.map((p) => p.id)).size !== body.paths.length) {
      return void res.status(400).json({ error: 'The same path was sent twice.' });
    }

    try {
      const saved = await inTransaction(pool, async (client) => {
        // One save at a time per route, so the revision check below cannot be overtaken.
        await client.query('SELECT 1 FROM routes WHERE id = $1 FOR UPDATE', [routeId]);
        const plan = await readPlan(client, routeId);
        if (!plan) throw new PlanError(404, 'Route not found');
        for (const path of body.paths) checkPath(path, plan.paths.find((p) => p.id === path.id));

        if (!body.confirm) {
          const inUse = await removedStopsInUse(client, body, plan);
          if (inUse.length > 0) {
            throw new PlanError(409, 'Some of the stops you removed are used by trips. Confirm to remove them.', { stops_in_use: inUse });
          }
        }
        for (const path of body.paths) await writePath(client, routeId, path);
        return readPlan(client, routeId);
      });
      res.json(saved);
    } catch (err) {
      if (err instanceof PlanError) return void res.status(err.status).json({ error: err.message, ...err.extra });
      throw err;
    }
  });
}
