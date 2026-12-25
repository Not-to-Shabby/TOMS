import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../lib/api';
import OccupancySection from './OccupancySection';

afterEach(() => vi.restoreAllMocks());

const hours = (busy: Record<number, [number, number]> = {}) =>
  Array.from({ length: 24 }, (_, hour) => ({ hour, average: busy[hour]?.[0] ?? 0, highest: busy[hour]?.[1] ?? 0 }));

const none = {
  timezone: 'Asia/Manila', days_with_trips: 0, trips: 0, passengers: 0, cut_off_trips: 0, cut_off_passengers: 0,
  hours: hours(), stops: [], full_bus: [],
};
const some = {
  ...none, days_with_trips: 2, trips: 9, passengers: 14, cut_off_trips: 2, cut_off_passengers: 3,
  hours: hours({ 7: [6.5, 12], 8: [3, 5] }),
  stops: [{ stop: 'Market', boardings: 9, alightings: 2 }, { stop: 'Unknown', boardings: 1, alightings: 0 }],
  full_bus: [{ date: '2026-11-09', minutes: 65 }, { date: '2026-11-10', minutes: 0 }],
};

function mockApi(occupancy: (url: string) => Promise<unknown>) {
  return vi.spyOn(api, 'get').mockImplementation((url: string) =>
    url === '/vehicles' ? Promise.resolve({ data: [{ id: 'BUS-1' }, { id: 'BUS-2' }] }) : occupancy(url),
  );
}

describe('OccupancySection', () => {
  it('says there were no trips instead of drawing empty charts', async () => {
    mockApi(() => Promise.resolve({ data: none }));
    render(<OccupancySection days={7} />);
    expect(await screen.findByText('No trips in this period')).toBeInTheDocument();
    expect(screen.queryByText('Passengers aboard by hour of day')).not.toBeInTheDocument();
    expect(screen.queryByRole('table')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Export hourly CSV' })).toBeDisabled();
  });

  it('gives every chart in words or a table, and says how many trips were cut off', async () => {
    mockApi(() => Promise.resolve({ data: some }));
    render(<OccupancySection days={7} />);
    expect(await screen.findByText(/Busiest hour 07:00–08:00: 6.5 aboard on average, 12 at the highest/)).toBeInTheDocument();
    expect(screen.getByText(/^2 trips \(3 passengers\) of 9 had no return recorded/)).toBeInTheDocument();
    expect(screen.getByRole('row', { name: '07:00–08:00 6.5 12', hidden: true })).toBeInTheDocument();
    expect(within(screen.getByRole('row', { name: /Market/ })).getAllByRole('cell').map((c) => c.textContent)).toEqual(['Market', '9', '2']);
    expect(screen.getByRole('row', { name: /Unknown/ })).toBeInTheDocument();
    expect(screen.getByText(/1 h 05 min in total, on 1 of 2 days with trips/)).toBeInTheDocument();
  });

  it('asks again for the chosen vehicle and days, and exports the same selection', async () => {
    const get = mockApi(() => Promise.resolve({ data: some, headers: {} }));
    const view = render(<OccupancySection days={7} />);
    await screen.findByRole('option', { name: 'BUS-2' });
    fireEvent.change(screen.getByLabelText('Vehicle'), { target: { value: 'BUS-2' } });
    await waitFor(() => expect(get).toHaveBeenCalledWith('/analytics/occupancy?days=7&vehicle_id=BUS-2'));
    view.rerender(<OccupancySection days={30} />);
    await waitFor(() => expect(get).toHaveBeenCalledWith('/analytics/occupancy?days=30&vehicle_id=BUS-2'));
    await screen.findByText('Passengers aboard by hour of day');
    fireEvent.click(screen.getByRole('button', { name: 'Export hourly CSV' }));
    expect(get).toHaveBeenCalledWith('/export/occupancy?days=30&vehicle_id=BUS-2', { responseType: 'blob' });
  });

  it('does not say "no trips" when the figures could not be loaded, and tries again', async () => {
    let fail = true;
    mockApi(() => (fail ? Promise.reject(new Error('down')) : Promise.resolve({ data: some })));
    render(<OccupancySection days={7} />);
    const retry = await screen.findByRole('button', { name: /try again|retry/i });
    expect(screen.queryByText('No trips in this period')).not.toBeInTheDocument();
    fail = false;
    fireEvent.click(retry);
    expect(await screen.findByText('Passengers aboard by hour of day')).toBeInTheDocument();
  });
});
