import axios from 'axios';
import type { LonLat } from './routeDraft';

/** The public OSRM demo server: no uptime promise, for light use. Only the line on this page depends on it. */
const OSRM = 'https://router.project-osrm.org/route/v1/driving';

const cache = new Map<string, LonLat[]>();

/** The points as OSRM takes them. Also what identifies a line, so an answer for older points is never drawn. */
export const lineKey = (points: { lat: number; lon: number }[]): string => points.map((p) => `${p.lon},${p.lat}`).join(';');

/** The road line through the points of `key`. Rejects when the server fails or finds no road between them. */
export async function snapToRoads(key: string): Promise<LonLat[]> {
  const known = cache.get(key);
  if (known) return known;
  const res = await axios.get(`${OSRM}/${key}?overview=full&geometries=geojson`, { timeout: 15_000 });
  const line = res.data?.routes?.[0]?.geometry?.coordinates as LonLat[] | undefined;
  if (!line || line.length < 2) throw new Error('OSRM found no route');
  cache.set(key, line);
  return line;
}
