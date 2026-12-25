/** What the Route Builder edits, and the geometry and rules around it. No React and no network here. */

export type PointKind = 'stop' | 'shape';

export interface ServerPoint {
  id: number;
  kind: PointKind;
  name: string;
  lat: number;
  lon: number;
  radius_m: number;
}

/** A point being edited. `id` is missing until the server has saved it; `key` tells rows apart on screen. */
export interface DraftPoint extends Omit<ServerPoint, 'id'> {
  key: string;
  id?: number;
}

export interface Schedule {
  active_days: string;
  start_time: string;
  end_time: string;
}

export interface PlanPath {
  id: number;
  name: string;
  color: string;
  revision: string;
  schedule: Schedule | null;
  points: ServerPoint[];
}

export interface Plan {
  route: { id: number; name: string };
  /** The one path the phones are sent, as the server picks it. Null when no path has a stop. */
  phone_path_id: number | null;
  pathless_stops: number;
  paths: PlanPath[];
}

export interface Draft {
  points: DraftPoint[];
  schedule: Schedule | null;
}

export const DEFAULT_RADIUS_M = 100;
export const DEFAULT_SCHEDULE: Schedule = { active_days: 'mon,tue,wed,thu,fri,sat,sun', start_time: '00:00', end_time: '23:59' };

export const draftOf = (path: PlanPath): Draft => ({
  points: path.points.map((p) => ({ ...p, key: `s${p.id}` })),
  schedule: path.schedule,
});

/** The points as the server takes them. */
export const pointsToSend = (draft: Draft) =>
  draft.points.map(({ id, kind, name, lat, lon, radius_m }) => ({ id, kind, name, lat, lon, radius_m }));

export const sameDraft = (a: Draft, b: Draft): boolean =>
  JSON.stringify([pointsToSend(a), a.schedule]) === JSON.stringify([pointsToSend(b), b.schedule]);

/** Why this path cannot be saved yet, or null. The server checks the same rules. */
export function draftProblem(draft: Draft, savedPointCount: number): string | null {
  const stops = draft.points.filter((p) => p.kind === 'stop');
  const unnamed = stops.findIndex((s) => s.name.trim() === '');
  if (unnamed !== -1) return `Stop ${unnamed + 1} needs a name.`;
  if (stops.length < 2 && !(draft.points.length === 0 && savedPointCount === 0)) return 'A path needs at least two stops.';
  if (draft.schedule && draft.schedule.active_days === '') return 'Pick at least one day for the schedule.';
  return null;
}

/** The path the phones will be sent once this draft is saved: the lowest id that has a stop, as on the server. */
export function phonePathAfterSave(plan: Plan, activePathId: number, draft: Draft): number | null {
  const hasStop = (points: { kind: PointKind }[]) => points.some((p) => p.kind === 'stop');
  return [...plan.paths].sort((a, b) => a.id - b.id).find((p) => hasStop(p.id === activePathId ? draft.points : p.points))?.id ?? null;
}

const sameName = (a: string, b: string) => a.trim().toLowerCase() === b.trim().toLowerCase();

/** `name`, or "name 2", "name 3" ... when it is already taken. */
export function distinctName(name: string, taken: string[]): string {
  const base = name.trim();
  if (!taken.some((t) => sameName(t, base))) return base;
  let n = 2;
  while (taken.some((t) => sameName(t, `${base} ${n}`))) n += 1;
  return `${base} ${n}`;
}

export const hasTwin = (point: DraftPoint, points: DraftPoint[]): boolean =>
  point.name.trim() !== '' && points.some((p) => p.kind === 'stop' && p.key !== point.key && sameName(p.name, point.name));

// --- Geometry -----------------------------------------------------------------------------------

export type LonLat = [number, number];

const EARTH_M = 6_371_008.8;
const rad = (deg: number) => (deg * Math.PI) / 180;
const deg = (r: number) => (r * 180) / Math.PI;

export function distanceM(lat1: number, lon1: number, lat2: number, lon2: number): number {
  const a = Math.sin(rad(lat2 - lat1) / 2) ** 2 + Math.cos(rad(lat1)) * Math.cos(rad(lat2)) * Math.sin(rad(lon2 - lon1) / 2) ** 2;
  return 2 * EARTH_M * Math.asin(Math.sqrt(a));
}

/** A circle of `radiusM` metres on the ground as a closed ring, so the map scales it like everything else. */
export function circleRing(lat: number, lon: number, radiusM: number, steps = 64): LonLat[] {
  const dLat = deg(radiusM / EARTH_M);
  const dLon = dLat / Math.cos(rad(lat));
  return Array.from({ length: steps + 1 }, (_, i) => {
    const angle = (2 * Math.PI * (i % steps)) / steps;
    return [lon + dLon * Math.cos(angle), lat + dLat * Math.sin(angle)];
  });
}

/** Where in `points` a spot on the line belongs: after the point before it. `line` is the drawn, road-snapped line. */
export function insertionIndex(points: { lat: number; lon: number }[], line: LonLat[] | null, lat: number, lon: number): number {
  if (points.length < 2) return points.length;
  if (line && line.length > 1) {
    const nearest = (la: number, lo: number, from = 0) => {
      let best = from;
      let bestD = Infinity;
      for (let i = from; i < line.length; i++) {
        const d = distanceM(la, lo, line[i][1], line[i][0]);
        if (d < bestD) [best, bestD] = [i, d];
      }
      return best;
    };
    const spot = nearest(lat, lon);
    const at = points.map((p) => nearest(p.lat, p.lon));
    for (let i = 0; i < at.length - 1; i++) if (spot >= at[i] && spot <= at[i + 1]) return i + 1;
    return spot < at[0] ? 1 : points.length;
  }
  // Straight lines: the leg the spot makes the smallest detour from.
  let best = 1;
  let smallest = Infinity;
  for (let i = 0; i < points.length - 1; i++) {
    const [a, b] = [points[i], points[i + 1]];
    const detour = distanceM(a.lat, a.lon, lat, lon) + distanceM(lat, lon, b.lat, b.lon) - distanceM(a.lat, a.lon, b.lat, b.lon);
    if (detour < smallest) [best, smallest] = [i + 1, detour];
  }
  return best;
}
