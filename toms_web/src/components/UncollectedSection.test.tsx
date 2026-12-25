import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../lib/api';
import UncollectedSection from './UncollectedSection';

afterEach(() => vi.restoreAllMocks());

const trip = (n: number, over: Record<string, unknown> = {}) => ({
  id: `e${n}`, trip_id: `33333333-3333-4333-8333-33333333333${n}`, group: 'unaccounted', flags: [], fare_cents: 1500, event_cents: [],
  boarded_at: '2026-11-09T02:00:00.000Z', settled_at: null, shift_id: 's', shift_started_at: '2026-11-09T01:00:00.000Z',
  shift_ended_at: '2026-11-09T05:00:00.000Z', conductor: 'Demo Ana', vehicle_id: 'BUS-1', nfc_uid: `AABBCC0${n}`, card_state: 'LOST', ...over,
});
const none = {
  groups: { still_unpaid: { trips: 0, cents: 0 }, written_off: { trips: 0, cents: 0 }, paid_late: { trips: 0, cents: 0 }, unaccounted: { trips: 0, cents: 0 } },
  left_out: { trips: 0, cents: 0 }, conductors: [], trips: [],
};
const some = {
  groups: { still_unpaid: { trips: 1, cents: 1100 }, written_off: { trips: 1, cents: 2000 }, paid_late: { trips: 1, cents: 1500 }, unaccounted: { trips: 1, cents: 4000 } },
  left_out: { trips: 2, cents: 3000 },
  conductors: ['Demo Ana', 'Demo Ben'],
  trips: [
    trip(1, { fare_cents: 4000 }),
    trip(2, { group: 'still_unpaid', fare_cents: 1100, card_state: 'ASSIGNED_UNPAID' }),
    trip(3, { group: 'written_off', fare_cents: 2000, card_state: 'AVAILABLE', settled_at: '2026-11-09T05:00:00.000Z', flags: ['amount_mismatch'], event_cents: [100] }),
    trip(4, { group: 'paid_late', settled_at: '2026-11-09T03:00:00.000Z', card_state: 'AVAILABLE' }),
    trip(5, { group: null, flags: ['payment_without_unpaid_return'] }),
  ],
};

function show(answer: (url: string) => Promise<unknown>, days = 7) {
  const get = vi.spyOn(api, 'get').mockImplementation((url: string) =>
    url === '/vehicles' ? Promise.resolve({ data: [{ id: 'BUS-1' }, { id: 'BUS-2' }] }) : answer(url),
  );
  const ui = (d: number) => <MemoryRouter><UncollectedSection days={d} /></MemoryRouter>;
  const view = render(ui(days));
  return { get, setDays: (d: number) => view.rerender(ui(d)) };
}

describe('UncollectedSection', () => {
  it('says so when there is nothing, and offers no export', async () => {
    show(() => Promise.resolve({ data: none }));
    expect(await screen.findByText('No uncollected fares in this period')).toBeInTheDocument();
    expect(screen.queryByRole('table')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Export uncollected CSV' })).toBeDisabled();
  });

  it('still says which unpaid trips were left out when there is nothing else', async () => {
    show(() => Promise.resolve({ data: { ...none, left_out: { trips: 1, cents: 1500 } } }));
    expect(await screen.findByText('No uncollected fares in this period')).toBeInTheDocument();
    expect(screen.getByText(/Not included: 1 trip still unpaid \(₱15.00\) whose shift has not ended/)).toBeInTheDocument();
  });

  it('shows the four figures and the trips behind the one that is chosen', async () => {
    show(() => Promise.resolve({ data: some }));
    const figures = await screen.findByRole('group', { name: 'Uncollected fares by group' });
    expect(within(figures).getAllByRole('button').map((b) => b.textContent)).toEqual([
      'Still unpaid₱11.001 trip', 'Written off₱20.001 trip', 'Paid late₱15.001 trip', 'Unaccounted₱40.001 trip',
    ]);
    // Unaccounted money is opened first.
    expect(within(figures).getByRole('button', { name: /Unaccounted/ })).toHaveAttribute('aria-pressed', 'true');
    const lost = screen.getByText('AABBCC01').closest('tr')!;
    for (const text of ['Demo Ana', 'BUS-1', 'Card lost', '₱40.00']) expect(within(lost).getByText(text)).toBeInTheDocument();
    expect(within(lost).getByRole('link', { name: 'Audit log' })).toHaveAttribute('href', `/audit?search=${some.trips[0].trip_id}`);

    fireEvent.click(within(figures).getByRole('button', { name: /Written off/ }));
    expect(screen.queryByText('AABBCC01')).not.toBeInTheDocument();
    expect(within(screen.getByText('AABBCC03').closest('tr')!).getByText(/another amount.*recorded: ₱1.00/)).toBeInTheDocument();
  });

  it('lists records that do not fit apart from the four figures', async () => {
    show(() => Promise.resolve({ data: some }));
    expect(await screen.findByRole('heading', { name: 'Records to check' })).toBeInTheDocument();
    expect(within(screen.getByText('AABBCC05').closest('tr')!).getByText(/never came back unpaid. It is not counted/)).toBeInTheDocument();
  });

  it('filters by vehicle, conductor and days, and exports the same selection', async () => {
    const { get, setDays } = show(() => Promise.resolve({ data: some, headers: {} }));
    await screen.findByRole('option', { name: 'BUS-2' });
    fireEvent.change(screen.getByLabelText('Vehicle'), { target: { value: 'BUS-2' } });
    await waitFor(() => expect(get).toHaveBeenCalledWith('/analytics/uncollected?days=7&vehicle_id=BUS-2'));
    fireEvent.change(await screen.findByLabelText('Conductor'), { target: { value: 'Demo Ben' } });
    setDays(30);
    await waitFor(() => expect(get).toHaveBeenCalledWith('/analytics/uncollected?days=30&vehicle_id=BUS-2&conductor=Demo+Ben'));
    await screen.findByRole('group', { name: 'Uncollected fares by group' });
    fireEvent.click(screen.getByRole('button', { name: 'Export uncollected CSV' }));
    expect(get).toHaveBeenCalledWith('/export/uncollected?days=30&vehicle_id=BUS-2&conductor=Demo+Ben', { responseType: 'blob' });
  });

  it('does not say there is nothing when the figures could not be loaded', async () => {
    show(() => Promise.reject(new Error('down')));
    expect(await screen.findByRole('button', { name: 'Try again' })).toBeInTheDocument();
    expect(screen.queryByText('No uncollected fares in this period')).not.toBeInTheDocument();
  });
});
