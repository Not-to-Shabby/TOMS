import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../lib/api';
import AuditLogs from './AuditLogs';

afterEach(() => vi.restoreAllMocks());

const boarding = {
  id: 1, event_id: '11111111-1111-4111-8111-111111111111', event_type: 'trip_created', timestamp: '2026-11-09T01:00:00.000Z',
  clock_suspect: false, vehicle_id: 'BUS-1', device_id: 'phone-made-up', delivery_channel: 'data_a', card_uuid: null,
  nfc_uid: 'AABBCCDD', card_state: null, boarding_stop_id: '1', declared_destination_stop_id: '2', actual_destination_stop_id: null,
  boarding_stop_name: 'Market', declared_destination_stop_name: 'Pier', discount_category_id: null, computed_fare_centavos: 4200,
  fare_centavos: 4000, discount_centavos: 300, fare_version: 3, override_reason: 'made-up reason', gps_lat: 8.2, gps_lon: 124.2,
  gps_accuracy_m: 5, passenger_count: 3,
  passengers: [{ categoryId: null, count: 2, fareCentavos: 3000 }, { categoryId: 'student', count: 1, fareCentavos: 1200 }],
};
const paid = { ...boarding, id: 2, event_type: 'card_state_changed', card_state: 'ASSIGNED_PAID', passengers: [], fare_centavos: null };

function renderPage(logs: unknown[] = [boarding, paid]) {
  const get = vi.spyOn(api, 'get').mockResolvedValue({ data: { logs, metadata: { total: 40, page: 1, limit: 15, totalPages: 3 } } });
  render(<MemoryRouter><AuditLogs /></MemoryRouter>);
  return get;
}

describe('AuditLogs', () => {
  it('keeps six columns in the table and shows events in plain words', async () => {
    renderPage();
    const row = (await screen.findByText('Boarded')).closest('tr')!;
    expect(screen.getAllByRole('columnheader').map((h) => h.textContent)).toEqual(['Time', 'Vehicle', 'Event', 'Card', 'Fare', 'From – To', '']);
    expect(within(row).getByText('Market ➔ Pier')).toBeInTheDocument();
    expect(screen.getByText('Paid')).toBeInTheDocument();
    expect(screen.queryByText(/trip_created|ASSIGNED_PAID|phone-made-up/)).not.toBeInTheDocument();
  });

  it('opens a row to show the rest with the raw code, and closes it again', async () => {
    renderPage();
    const button = await screen.findByRole('button', { name: /Details of Boarded/ });
    expect(button).toHaveAttribute('aria-expanded', 'false');
    fireEvent.click(button);
    expect(button).toHaveAttribute('aria-expanded', 'true');
    const details = document.getElementById(button.getAttribute('aria-controls')!)!;
    for (const text of ['trip_created', 'phone-made-up', 'Main data connection (data_a)', '₱3.00', '3', 'made-up reason', '8.20000, 124.20000 ±5 m', '2 × Regular fare: ₱30.00', '1 × Student: ₱12.00']) {
      expect(within(details).getByText(text), text).toBeInTheDocument();
    }

    // Opening another row by clicking anywhere on it closes this one.
    fireEvent.click(screen.getByText('Paid'));
    expect(screen.getByText('card_state_changed: ASSIGNED_PAID')).toBeInTheDocument();
    expect(screen.queryByText('trip_created')).not.toBeInTheDocument();
    fireEvent.click(screen.getByText('Paid'));
    expect(screen.queryByText('card_state_changed: ASSIGNED_PAID')).not.toBeInTheDocument();
  });

  it('still searches, pages and exports as before', async () => {
    const get = renderPage();
    await screen.findByText('Boarded');
    fireEvent.change(screen.getByPlaceholderText(/Search by UID/), { target: { value: 'BUS-1' } });
    fireEvent.click(screen.getByRole('button', { name: 'Search Logs' }));
    await waitFor(() => expect(get).toHaveBeenCalledWith('/audit/logs', { params: { page: 1, limit: 15, search: 'BUS-1' } }));
    await screen.findByText('Boarded');
    fireEvent.click(screen.getByRole('button', { name: /Next/ }));
    await waitFor(() => expect(get).toHaveBeenCalledWith('/audit/logs', { params: { page: 2, limit: 15, search: 'BUS-1' } }));
    fireEvent.click(screen.getByRole('button', { name: 'Export CSV' }));
    expect(get).toHaveBeenCalledWith('/export/audit', { responseType: 'blob' });
  });
});
