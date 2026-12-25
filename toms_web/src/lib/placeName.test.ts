import axios from 'axios';
import { afterEach, beforeEach, describe, expect, it, vi, type MockInstance } from 'vitest';
import { MAX_NAME_LENGTH, MIN_GAP_MS, nameFromPlace, suggestStopName, type NominatimPlace } from './placeName';

const [LAT, LON] = [8.228, 124.2422];
const around = (d: number) => [LAT - d, LAT + d, LON - d, LON + d].map(String);
// The shape of real answers for Iligan, cut down to what is read.
const shop: NominatimPlace = {
  name: 'Squarre Land', category: 'shop', boundingbox: around(0.0001),
  address: { shop: 'Squarre Land', road: 'Antonio F. Areola Street', quarter: 'Tambacan', suburb: 'Ubaldo D. Laya', city: 'Iligan', postcode: '9200' },
};
const road: NominatimPlace = {
  name: 'Circumferential Road 3', category: 'highway', boundingbox: around(0.001),
  address: { road: 'Circumferential Road 3', neighbourhood: 'Purok 16', suburb: 'Cabili', city: 'Iligan', country: 'Philippines' },
};

describe('nameFromPlace', () => {
  const name = (p: NominatimPlace) => nameFromPlace(p, LAT, LON);

  it('prefers a landmark at the pin', () => {
    expect(name(shop)).toBe('Squarre Land');
  });

  it('ignores a landmark that is not at the pin, and uses the road and barangay', () => {
    const far = [LAT + 0.002, LAT + 0.003, LON, LON + 0.001].map(String); // over 200 m away
    expect(name({ ...shop, boundingbox: far })).toBe('Antonio F. Areola St, Ubaldo D. Laya');
    expect(name({ ...shop, boundingbox: undefined })).toBe('Antonio F. Areola St, Ubaldo D. Laya');
  });

  it('uses road plus barangay, shortened, and only the road when both do not fit', () => {
    expect(name(road)).toBe('Circumferential Rd 3, Cabili');
    expect(name({ ...road, address: { road: 'Andres Bonifacio Avenue', suburb: 'Santa Filomena de Iligan' } })).toBe('Andres Bonifacio Ave');
    expect(name({ ...road, address: { road: 'Andres Bonifacio Avenue' } })).toBe('Andres Bonifacio Ave');
  });

  it('falls back to the barangay alone, whichever field it is in', () => {
    expect(name({ name: '', category: 'highway', address: { suburb: 'Del Carmen', village: 'Puga-an', city: 'Iligan' } })).toBe('Del Carmen');
    expect(name({ name: '', category: 'highway', address: { village: 'Bonbonon', city: 'Iligan' } })).toBe('Bonbonon');
  });

  it('gives nothing rather than a city, a postcode or an error', () => {
    expect(name({ name: 'Iligan', category: 'place', address: { city: 'Iligan', postcode: '9200' } })).toBeNull();
    expect(name({ error: 'Unable to geocode' })).toBeNull();
    expect(name({})).toBeNull();
  });

  it('keeps long names short, using a short name when the map has one', () => {
    const msu = { ...shop, name: 'Mindanao State University - Iligan Institute of Technology' };
    expect(name(msu)).toBe('Mindanao State University');
    expect(name({ ...msu, namedetails: { short_name: 'MSU-IIT' } })).toBe('MSU-IIT');
    const long = name({ ...shop, name: 'The Very Long Name Of A Place That Never Seems To End At All' })!;
    expect(long).toBe('The Very Long Name Of A Place That Never');
    expect(long.length).toBeLessThanOrEqual(MAX_NAME_LENGTH);
  });
});

describe('suggestStopName', () => {
  let n = 0;
  /** A spot no other test has asked about, so the cache does not answer. */
  const spot = (): [number, number] => [LAT, LON + ++n];
  let get: MockInstance<typeof axios.get>;
  beforeEach(async () => {
    vi.useFakeTimers();
    vi.setSystemTime(Date.now() + 1_000_000 * ++n);
    get = vi.spyOn(axios, 'get').mockResolvedValue({ data: road });
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('asks once for a spot and then remembers it, also when nothing was found', async () => {
    const [a, b] = spot();
    expect(await suggestStopName(a, b)).toBe('Circumferential Rd 3, Cabili');
    expect(await suggestStopName(a, b)).toBe('Circumferential Rd 3, Cabili');
    expect(get).toHaveBeenCalledTimes(1);

    get.mockResolvedValue({ data: { error: 'Unable to geocode' } });
    const [c, d] = spot();
    const first = suggestStopName(c, d);
    await vi.advanceTimersByTimeAsync(MIN_GAP_MS);
    expect(await first).toBeNull();
    expect(await suggestStopName(c, d)).toBeNull();
    expect(get).toHaveBeenCalledTimes(2);
  });

  it('sends at most one request a second', async () => {
    const at: number[] = [];
    get.mockImplementation(async () => {
      at.push(Date.now());
      return { data: road };
    });
    const all = Promise.all([suggestStopName(...spot()), suggestStopName(...spot()), suggestStopName(...spot())]);
    await vi.advanceTimersByTimeAsync(5 * MIN_GAP_MS);
    await all;
    expect(at).toHaveLength(3);
    expect(at[1] - at[0]).toBeGreaterThanOrEqual(1000);
    expect(at[2] - at[1]).toBeGreaterThanOrEqual(1000);
  });

  it('never sends a lookup that was cancelled while waiting', async () => {
    await suggestStopName(...spot());
    const stop = new AbortController();
    const waiting = suggestStopName(...spot(), stop.signal).catch(() => 'cancelled');
    stop.abort();
    await vi.advanceTimersByTimeAsync(2 * MIN_GAP_MS);
    expect(await waiting).toBe('cancelled');
    expect(get).toHaveBeenCalledTimes(1);
  });

  it('rejects on failure, does not remember it, and the next lookup still works', async () => {
    const [a, b] = spot();
    get.mockRejectedValueOnce(new Error('429'));
    await expect(suggestStopName(a, b)).rejects.toThrow('429');
    const again = suggestStopName(a, b);
    await vi.advanceTimersByTimeAsync(MIN_GAP_MS);
    expect(await again).toBe('Circumferential Rd 3, Cabili');
  });
});
