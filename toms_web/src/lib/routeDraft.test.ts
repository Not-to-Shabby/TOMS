import { describe, expect, it } from 'vitest';
import { circleRing, distanceM, distinctName, draftProblem, insertionIndex, phonePathAfterSave, type DraftPoint, type Plan } from './routeDraft';

const point = (key: string, over: Partial<DraftPoint> = {}): DraftPoint => ({ key, kind: 'stop', name: key, lat: 8.2, lon: 124.2, radius_m: 100, ...over });

describe('circleRing', () => {
  it('is the radius in metres on the ground, in every direction and at any size', () => {
    for (const radius of [20, 100, 300]) {
      for (const lat of [8.2, 60]) {
        for (const [lon, la] of circleRing(lat, 124.2, radius)) {
          expect(Math.abs(distanceM(lat, 124.2, la, lon) - radius)).toBeLessThan(radius * 0.002);
        }
      }
    }
  });

  it('is a closed ring', () => {
    const ring = circleRing(8.2, 124.2, 100);
    expect(ring[0]).toEqual(ring.at(-1));
  });
});

describe('distinctName', () => {
  it('numbers a name that is taken, whatever its capitals', () => {
    expect(distinctName('Saray', ['Tibanga'])).toBe('Saray');
    expect(distinctName('Saray', ['saray '])).toBe('Saray 2');
    expect(distinctName('Saray', ['Saray', 'Saray 2'])).toBe('Saray 3');
  });
});

describe('draftProblem', () => {
  it('wants two named stops, and lets a new path stay empty', () => {
    const two = [point('A'), point('B')];
    expect(draftProblem({ points: two, schedule: null }, 2)).toBeNull();
    expect(draftProblem({ points: [two[0], point('B', { name: ' ' })], schedule: null }, 2)).toBe('Stop 2 needs a name.');
    expect(draftProblem({ points: [two[0], point('s', { kind: 'shape', name: '' })], schedule: null }, 2)).toMatch(/two stops/);
    expect(draftProblem({ points: [], schedule: null }, 2)).toMatch(/two stops/);
    expect(draftProblem({ points: [], schedule: null }, 0)).toBeNull();
    expect(draftProblem({ points: two, schedule: { active_days: '', start_time: '05:00', end_time: '06:00' } }, 2)).toMatch(/day/);
  });
});

describe('insertionIndex', () => {
  const line = [point('A', { lon: 0 }), point('B', { lon: 1 }), point('C', { lon: 2 })];

  it('puts a spot between the two points it lies between, on straight lines and on a road line', () => {
    expect(insertionIndex(line, null, 8.2, 1.5)).toBe(2);
    const roadLine = [0, 0.5, 1, 1.5, 2].map((x): [number, number] => [x, 8.2]);
    expect(insertionIndex(line, roadLine, 8.2, 0.5)).toBe(1);
    expect(insertionIndex(line, roadLine, 8.2, 1.5)).toBe(2);
  });
});

describe('phonePathAfterSave', () => {
  const plan = (counts: number[]): Plan => ({
    route: { id: 1, name: 'R' }, phone_path_id: null, pathless_stops: 0,
    paths: counts.map((n, i) => ({
      id: i + 1, name: `P${i + 1}`, color: '#fff', revision: 'r', schedule: null,
      points: Array.from({ length: n }, (_, k) => ({ id: k, kind: 'stop' as const, name: 'S', lat: 0, lon: 0, radius_m: 100 })),
    })),
  });

  it('is the lowest path id with a stop, counting the unsaved draft', () => {
    expect(phonePathAfterSave(plan([0, 2]), 2, { points: [point('A')], schedule: null })).toBe(2);
    expect(phonePathAfterSave(plan([0, 2]), 1, { points: [point('A')], schedule: null })).toBe(1);
    expect(phonePathAfterSave(plan([0, 2]), 1, { points: [point('s', { kind: 'shape' })], schedule: null })).toBe(2);
    expect(phonePathAfterSave(plan([0]), 1, { points: [], schedule: null })).toBeNull();
  });
});
