import { fireEvent, render, screen, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { api, tokenStore } from './lib/api';

vi.mock('maplibre-gl', () => ({ default: {} }));

let App: typeof import('./App').default;
beforeEach(async () => {
  vi.resetModules();
  tokenStore.set('made-up-token');
  // The router reads the address when the module loads, so the page is chosen first (one that draws no map).
  window.history.replaceState(null, '', '/audit');
  vi.spyOn(api, 'get').mockResolvedValue({ data: { logs: [], metadata: { total: 0, page: 1, limit: 15, totalPages: 1 } } });
  App = (await import('./App')).default;
});

describe('the menu', () => {
  it('groups the pages under three headings, with every address as it was', () => {
    render(<App />);
    const links = (heading: string) =>
      within(screen.getByRole('group', { name: heading })).getAllByRole('link').map((a) => [a.textContent, a.getAttribute('href')]);
    expect(links('Live')).toEqual([['Fleet Dashboard', '/']]);
    expect(links('Reports')).toEqual([['Analytics', '/analytics'], ['Audit Logs', '/audit']]);
    expect(links('Setup')).toEqual([
      ['Route Builder', '/routes'], ['Fleet Manager', '/vehicles'], ['Return Machines', '/return-machines'], ['Phones', '/phones'],
      ['Conductors', '/conductors'], ['Card Registry', '/cards'], ['Fare & LTFRB', '/fares'],
    ]);
    expect(screen.getAllByRole('link')).toHaveLength(10);
    expect(screen.getByText('Transportation Occupancy Monitoring System')).toBeInTheDocument();
  });

  it('closes the phone menu when a page is chosen, and keeps Sign out in it', () => {
    render(<App />);
    fireEvent.click(screen.getByRole('button', { name: 'Open menu' }));
    expect(within(document.getElementById('app-sidebar')!).getByRole('button', { name: 'Sign out' })).toBeInTheDocument();
    fireEvent.click(screen.getByRole('link', { name: 'Audit Logs' }));
    expect(screen.getByRole('button', { name: 'Open menu' })).toHaveAttribute('aria-expanded', 'false');
  });
});
