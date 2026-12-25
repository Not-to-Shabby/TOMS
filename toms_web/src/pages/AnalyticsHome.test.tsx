import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import { api } from '../lib/api';
import AnalyticsHome from './AnalyticsHome';

afterEach(() => vi.restoreAllMocks());

it('shows the uncollected fares and the occupancy for the days chosen on the page', async () => {
  const get = vi.spyOn(api, 'get').mockImplementation((url: string) =>
    url === '/vehicles' || url.startsWith('/analytics/revenue') ? Promise.resolve({ data: [] }) : Promise.reject({ response: { status: 404 } }),
  );
  render(<MemoryRouter><AnalyticsHome /></MemoryRouter>);
  expect(await screen.findByRole('heading', { name: 'Analytics' })).toBeInTheDocument();
  expect(screen.getByRole('heading', { name: 'Not collected' })).toBeInTheDocument();
  expect(screen.getByRole('heading', { name: 'Occupancy' })).toBeInTheDocument();
  expect(get).toHaveBeenCalledWith('/analytics/uncollected?days=7');
  expect(get).toHaveBeenCalledWith('/analytics/occupancy?days=7');
});
