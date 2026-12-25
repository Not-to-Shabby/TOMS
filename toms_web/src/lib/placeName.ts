import axios from 'axios';
import { distanceM } from './routeDraft';

/**
 * Suggests a short stop name for a pin. This file is the only place that knows the provider: to change it, replace
 * `lookup` (and the host in the Content-Security-Policy, deploy/Caddyfile).
 *
 * Provider: OpenStreetMap's public Nominatim server. Its rules (https://operations.osmfoundation.org/policies/nominatim/)
 * are what the code below follows: at most one request a second, only when a person has placed a pin (never while
 * dragging, never in bulk), answers cached, and OpenStreetMap credited where the name is shown. The browser's Referer
 * identifies the site. The limit is for the whole application, and this queue is per browser tab, so it relies on
 * there being only a few administrators.
 */

const URL = 'https://nominatim.openstreetmap.org/reverse';
export const MIN_GAP_MS = 1100;
export const MAX_NAME_LENGTH = 40;
/** A named place further from the pin than this is not what is at the stop. */
const LANDMARK_RANGE_M = 80;

/** The parts of a Nominatim `jsonv2` answer that are used. */
export interface NominatimPlace {
  error?: string;
  name?: string;
  category?: string;
  boundingbox?: string[];
  namedetails?: Record<string, string> | null;
  address?: Record<string, string>;
}

const ABBREVIATIONS: [RegExp, string][] = [
  [/\bStreet\b/g, 'St'],
  [/\bAvenue\b/g, 'Ave'],
  [/\bRoad\b/g, 'Rd'],
  [/\bHighway\b/g, 'Hwy'],
  [/\bBoulevard\b/g, 'Blvd'],
];

/** Fits the phone's buttons: drops what follows a dash, comma or bracket, then whole words from the end. */
function shorten(name: string): string {
  let s = name.trim();
  if (s.length <= MAX_NAME_LENGTH) return s;
  s = s.split(/\s+[-–—]\s+|\s*[,(]/)[0];
  while (s.length > MAX_NAME_LENGTH && s.includes(' ')) s = s.slice(0, s.lastIndexOf(' '));
  return s.slice(0, MAX_NAME_LENGTH).trim();
}

/** Metres from the pin to the nearest edge of the place, 0 when the pin is inside it. */
function metresFrom(place: NominatimPlace, lat: number, lon: number): number {
  const [south, north, west, east] = (place.boundingbox ?? []).map(Number);
  if (![south, north, west, east].every(Number.isFinite)) return Infinity;
  const clamp = (v: number, lo: number, hi: number) => Math.min(Math.max(v, lo), hi);
  return distanceM(lat, lon, clamp(lat, south, north), clamp(lon, west, east));
}

/** Landmark, else road and barangay, else barangay. Null when there is none of them. Never a full address. */
export function nameFromPlace(place: NominatimPlace, lat: number, lon: number): string | null {
  if (place.error) return null;
  const address = place.address ?? {};
  const isLandmark = !!place.name && !['highway', 'place', 'boundary'].includes(place.category ?? '');
  if (isLandmark && metresFrom(place, lat, lon) <= LANDMARK_RANGE_M) {
    return shorten(place.namedetails?.short_name || place.name!);
  }

  // OpenStreetMap has no one field for a barangay here: Iligan's are mapped as suburbs or villages.
  const barangay = address.suburb ?? address.village ?? address.quarter ?? null;
  const road = address.road ? ABBREVIATIONS.reduce((s, [from, to]) => s.replace(from, to), address.road) : null;
  if (road) {
    const both = barangay ? `${road}, ${barangay}` : road;
    return both.length <= MAX_NAME_LENGTH ? both : shorten(road);
  }
  return barangay ? shorten(barangay) : null;
}

async function lookup(lat: number, lon: number, signal?: AbortSignal): Promise<NominatimPlace> {
  const params = { format: 'jsonv2', lat, lon, zoom: 18, layer: 'poi,address', namedetails: 1, 'accept-language': 'en' };
  return (await axios.get<NominatimPlace>(URL, { params, signal, timeout: 10_000 })).data;
}

const cache = new Map<string, string | null>();
let queue: Promise<unknown> = Promise.resolve();
let lastRequestAt = -Infinity;

/**
 * A name for the pin, or null when nothing there has one. Rejects when the lookup failed or `signal` cancelled it; a
 * lookup cancelled while it waits its turn is never sent.
 */
export function suggestStopName(lat: number, lon: number, signal?: AbortSignal): Promise<string | null> {
  const key = `${lat.toFixed(5)},${lon.toFixed(5)}`; // about a metre
  const run = async () => {
    if (cache.has(key)) return cache.get(key)!;
    signal?.throwIfAborted();
    const wait = lastRequestAt + MIN_GAP_MS - Date.now();
    if (wait > 0) await new Promise((r) => setTimeout(r, wait));
    signal?.throwIfAborted();
    lastRequestAt = Date.now();
    const name = nameFromPlace(await lookup(lat, lon, signal), lat, lon);
    cache.set(key, name);
    return name;
  };
  const result = queue.then(run);
  queue = result.catch(() => undefined);
  return result;
}
