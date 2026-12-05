import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../lib/api';
import type { FleetStatus } from '../lib/fleet';

/** A stand-in socket: tests fire the server's events by hand with `emit`. */
const fake = vi.hoisted(() => {
  const handlers: Record<string, ((...args: unknown[]) => void)[]> = {};
  const socket = {
    active: true,
    on: (name: string, fn: (...args: unknown[]) => void) => {
      (handlers[name] ??= []).push(fn);
      return socket;
    },
    disconnect: () => undefined,
  };
  return {
    socket,
    handlers,
    emit: (name: string, ...args: unknown[]) => (handlers[name] ?? []).forEach((fn) => fn(...args)),
  };
});

vi.mock('socket.io-client', () => ({ io: () => fake.socket }));

// jsdom has no WebGL; the map is a no-op here. The markers are checked through the vehicle list instead.
vi.mock('maplibre-gl', () => {
  class Map {
    addControl() {}
    remove() {}
  }
  class Marker {
    setLngLat() { return this; }
    addTo() { return this; }
    remove() {}
    getElement() { return document.createElement('button'); }
  }
  class NavigationControl {}
  return { default: { Map, Marker, NavigationControl } };
});
vi.mock('maplibre-gl/dist/maplibre-gl.css', () => ({}));

import DashboardHome from './DashboardHome';

const minutesAgo = (m: number) => new Date(Date.now() - m * 60_000).toISOString();

function bus(over: Partial<FleetStatus> = {}): FleetStatus {
  return {
    vehicle_id: 'BUS-1',
    occupancy_now: 3,
    max_capacity: 14,
    seat_map: null,
    last_updated: minutesAgo(1),
    daily_revenue: 12345,
    status: 'Active',
    assigned_route_name: 'Iligan–Tubod',
    assigned_conductor_name: 'Ana',
    ...over,
  };
}

/** The two reads the page makes: the fleet, and recent audit rows for the feed. `state.fleet` can be changed between reads. */
function serve(rows: FleetStatus[], logs: unknown[] | Error = []) {
  const state = { fleet: rows };
  const get = vi.spyOn(api, 'get').mockImplementation((url: string) => {
    if (url === '/audit/logs') return logs instanceof Error ? Promise.reject(logs) : Promise.resolve({ data: { logs } });
    return Promise.resolve({ data: state.fleet });
  });
  return { get, state };
}

const fleetCalls = (get: { mock: { calls: unknown[][] } }) => get.mock.calls.filter((c) => c[0] === '/fleet/status').length;

afterEach(() => {
  vi.restoreAllMocks();
  for (const k of Object.keys(fake.handlers)) delete fake.handlers[k];
  fake.socket.active = true;
});

describe('DashboardHome', () => {
  it('says the link is live only after the socket connects, and says so when it drops', async () => {
    serve([bus()]);
    render(<DashboardHome />);
    expect(screen.getByRole('status')).toHaveTextContent('Connecting');
    expect(screen.queryByText(/Live Connection Active/)).toBeNull();

    act(() => fake.emit('connect'));
    expect(screen.getByRole('status')).toHaveTextContent(/^Live$/);

    act(() => fake.emit('disconnect', 'transport close'));
    expect(screen.getByRole('status')).toHaveTextContent('Reconnecting');

    act(() => fake.emit('disconnect', 'io server disconnect'));
    expect(screen.getByRole('status')).toHaveTextContent('Not live');
  });

  it('calls a refused connection with no retry "not live"', async () => {
    serve([]);
    render(<DashboardHome />);
    fake.socket.active = false;
    act(() => fake.emit('connect_error', new Error('unauthorised')));
    expect(screen.getByRole('status')).toHaveTextContent('Not live');
  });

  it('shows a failed load as an error with Try again, not as an empty fleet', async () => {
    let fail = true;
    const get = vi.spyOn(api, 'get').mockImplementation((url: string) => {
      if (url === '/audit/logs') return Promise.resolve({ data: { logs: [] } });
      if (fail) {
        fail = false;
        return Promise.reject(new Error('500'));
      }
      return Promise.resolve({ data: [bus()] });
    });
    vi.spyOn(console, 'error').mockImplementation(() => undefined);
    render(<DashboardHome />);

    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('Could not load the fleet');
    expect(screen.queryByText(/No vehicles yet/)).toBeNull();
    // No invented zeros under the error.
    expect(screen.getByLabelText('Today')).not.toHaveTextContent(/₱0\.00|0 of 0/);

    fireEvent.click(within(alert).getByRole('button', { name: 'Try again' }));
    await waitFor(() => expect(screen.queryByRole('alert')).toBeNull());
    expect(fleetCalls(get)).toBe(2);
    expect(screen.getByRole('button', { name: /BUS-1/ })).toBeInTheDocument();
  });

  it('says plainly when there are no vehicles', async () => {
    serve([]);
    render(<DashboardHome />);
    expect(await screen.findByText(/No vehicles yet/)).toBeInTheDocument();
  });

  it('lists vehicles as buttons, those that need someone first, with status in words', async () => {
    serve([
      bus({ vehicle_id: 'BUS-1' }),
      bus({ vehicle_id: 'BUS-2', occupancy_now: 14 }),
      bus({ vehicle_id: 'BUS-3', status: 'Maintenance' }),
      bus({ vehicle_id: 'BUS-4', last_updated: minutesAgo(45) }),
    ]);
    render(<DashboardHome />);
    await screen.findByRole('button', { name: /BUS-1/ });

    const rows = within(screen.getByRole('region', { name: 'Vehicles' })).getAllByRole('button');
    expect(rows.map((r) => r.textContent?.match(/BUS-\d/)?.[0])).toEqual(['BUS-2', 'BUS-4', 'BUS-1', 'BUS-3']);
    expect(rows[0]).toHaveTextContent('Full');
    expect(rows[1]).toHaveTextContent('No recent upload');
    expect(rows[2]).not.toHaveTextContent(/Full|Offline|maintenance|upload/);
    expect(rows[3]).toHaveTextContent('In maintenance');
    expect(rows[2]).toHaveTextContent('₱123.45');
    expect(rows[2]).toHaveTextContent('3 / 14');
  });

  it('adds up the figures from the same rows', async () => {
    serve([bus({ vehicle_id: 'BUS-1', occupancy_now: 14 }), bus({ vehicle_id: 'BUS-2', status: 'Offline', occupancy_now: 0, daily_revenue: 100 })]);
    render(<DashboardHome />);
    await screen.findByRole('button', { name: /BUS-1/ });
    const figures = screen.getByLabelText('Today');
    expect(figures).toHaveTextContent('Running1 of 2');
    expect(figures).toHaveTextContent('Aboard14 of 14 seats');
    expect(figures).toHaveTextContent('₱124.45');
    expect(figures).toHaveTextContent('Need attention1');
  });

  it('applies a live fleet_update to the list and an open panel', async () => {
    serve([bus()]);
    render(<DashboardHome />);
    fireEvent.click(await screen.findByRole('button', { name: /BUS-1/ }));
    const dialog = screen.getByRole('dialog', { name: 'BUS-1' });
    expect(dialog).toHaveTextContent('3 of 14');

    act(() => fake.emit('fleet_update', bus({ occupancy_now: 9 })));
    expect(dialog).toHaveTextContent('9 of 14');
  });

  it('never draws a grid of "Empty" seats, and says seats are not recorded', async () => {
    serve([bus()]);
    render(<DashboardHome />);
    fireEvent.click(await screen.findByRole('button', { name: /BUS-1/ }));
    const dialog = screen.getByRole('dialog', { name: 'BUS-1' });
    expect(within(dialog).queryByText('Empty')).toBeNull();
    expect(dialog).toHaveTextContent('Seats are not recorded one by one');

    fireEvent.click(within(dialog).getByRole('button', { name: 'Close' }));
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('puts feed events at the top of the live feed, without emoji', async () => {
    serve([]);
    render(<DashboardHome />);
    const feed = screen.getByRole('region', { name: 'Live feed' });
    expect(await within(feed).findByText(/No boardings, payments or returns recorded yet/)).toBeInTheDocument();

    const base = { vehicle_id: 'BUS-1', card_state: null, passenger_count: 1, fare_centavos: null, destination_stop_id: null };
    act(() => fake.emit('new_event', { ...base, event_type: 'trip_created' }));
    act(() => fake.emit('new_event', { ...base, event_type: 'card_state_changed', card_state: 'LOST' }));
    const items = within(feed).getAllByRole('listitem');
    expect(items[0]).toHaveTextContent('BUS-1: card marked lost');
    expect(items[1]).toHaveTextContent('BUS-1: 1 passenger boarded');
    expect(feed.textContent).not.toMatch(/\p{Extended_Pictographic}/u);
  });

  it('re-reads the fleet when dispatch changes', async () => {
    const { state } = serve([bus()]);
    render(<DashboardHome />);
    await screen.findByRole('button', { name: /BUS-1/ });
    state.fleet = [bus({ assigned_conductor_name: 'Ben' })];
    act(() => fake.emit('dispatch_updated'));
    await waitFor(() => expect(screen.getByRole('button', { name: /BUS-1/ })).toHaveTextContent('Ben'));
  });

  it('opens the feed with recent boardings, payments and returns, newest first, skipping other events', async () => {
    const at = (m: number) => new Date(Date.now() - m * 60_000).toISOString();
    const row = { vehicle_id: 'BUS-1', card_state: null, passenger_count: 2, fare_centavos: null, declared_destination_stop_id: null };
    const get = serve([bus()], [
      { ...row, event_type: 'card_state_changed', card_state: 'ASSIGNED_PAID', fare_centavos: 5400, timestamp: at(2) },
      { ...row, event_type: 'device_status', timestamp: at(3) },
      { ...row, event_type: 'trip_created', declared_destination_stop_id: 'Tubod', timestamp: at(5) },
    ]).get;
    render(<DashboardHome />);
    const feed = screen.getByRole('region', { name: 'Live feed' });
    await waitFor(() => expect(within(feed).getAllByRole('listitem')).toHaveLength(2));
    const items = within(feed).getAllByRole('listitem');
    expect(items[0]).toHaveTextContent('BUS-1: paid ₱54.00 for 2 passengers');
    expect(items[1]).toHaveTextContent('BUS-1: 2 passengers boarded for Tubod');
    expect(get).toHaveBeenCalledWith('/audit/logs', expect.objectContaining({ params: expect.objectContaining({ page: 1 }) }));

    // A live event goes on top of the history.
    act(() => fake.emit('new_event', { ...row, event_type: 'card_state_changed', card_state: 'RETURNED', destination_stop_id: null }));
    expect(within(feed).getAllByRole('listitem')[0]).toHaveTextContent('BUS-1: card returned');
  });

  it('says so when recent activity cannot be loaded, and still shows live events', async () => {
    serve([bus()], new Error('500'));
    render(<DashboardHome />);
    const feed = screen.getByRole('region', { name: 'Live feed' });
    expect(await within(feed).findByText(/Could not load recent activity/)).toBeInTheDocument();
    act(() => fake.emit('new_event', { vehicle_id: 'BUS-1', card_state: null, passenger_count: 1, fare_centavos: null, destination_stop_id: null, event_type: 'trip_created' }));
    expect(within(feed).getAllByRole('listitem')[0]).toHaveTextContent('BUS-1: 1 passenger boarded');
  });
});
