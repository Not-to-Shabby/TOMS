import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { createMemoryRouter, Link, RouterProvider } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi, type MockInstance } from 'vitest';
import { api } from '../lib/api';
import { suggestStopName } from '../lib/placeName';
import { snapToRoads } from '../lib/roadSnap';
import type { Plan, ServerPoint } from '../lib/routeDraft';

// The map needs WebGL, which jsdom does not have. Its props are what the page tells it and what it reports back.
type MapProps = Parameters<typeof import('../components/route/RouteMap').default>[0];
const map = vi.hoisted(() => ({ props: null as unknown }));
vi.mock('../components/route/RouteMap', () => ({
  default: (props: unknown) => {
    map.props = props;
    return <div data-testid="map" />;
  },
}));
const onMap = () => map.props as MapProps;
vi.mock('../lib/placeName', () => ({ suggestStopName: vi.fn() }));
vi.mock('../lib/roadSnap', async (original) => ({ ...(await original<typeof import('../lib/roadSnap')>()), snapToRoads: vi.fn() }));

import RouteBuilder from './RouteBuilder';

const stop = (id: number, name: string, over: Partial<ServerPoint> = {}): ServerPoint => ({ id, kind: 'stop', name, lat: 8.2 + id / 100, lon: 124.2, radius_m: 100, ...over });
let plans: Record<number, Plan>;
let put: MockInstance<typeof api.put>;
const names = () => screen.queryAllByRole('textbox', { name: /^Name of stop/ }).map((i) => (i as HTMLInputElement).value);
const click = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }));
const saveButton = () => screen.getByRole('button', { name: 'Save path' });

beforeEach(() => {
  vi.restoreAllMocks();
  plans = {
    1: {
      route: { id: 1, name: 'Tibanga - Pala-o' }, phone_path_id: 11, pathless_stops: 0,
      paths: [
        { id: 11, name: 'Primary', color: '#00d4ff', revision: 'r1', schedule: null, points: [stop(1, 'Tibanga'), stop(2, 'Saray'), stop(3, 'Pala-o')] },
        { id: 12, name: 'Inbound', color: '#ff7a59', revision: 'r2', schedule: null, points: [stop(4, 'Pala-o'), stop(5, 'Tibanga')] },
      ],
    },
    2: { route: { id: 2, name: 'Tubod' }, phone_path_id: null, pathless_stops: 0, paths: [{ id: 21, name: 'Primary', color: '#fff', revision: 'r3', schedule: null, points: [] }] },
  };
  vi.spyOn(api, 'get').mockImplementation((url: string) => {
    if (url === '/routes') return Promise.resolve({ data: [{ id: 1, name: 'Tibanga - Pala-o' }, { id: 2, name: 'Tubod' }] });
    return Promise.resolve({ data: plans[Number(url.split('/')[2])] });
  });
  put = vi.spyOn(api, 'put').mockImplementation((_url: string, body: unknown) => {
    const sent = (body as { paths: { id: number; points: ServerPoint[]; schedule: null }[] }).paths[0];
    const plan = structuredClone(plans[1]);
    Object.assign(plan.paths.find((p) => p.id === sent.id)!, { revision: 'next', schedule: sent.schedule, points: sent.points.map((p, i) => ({ ...p, id: p.id ?? 900 + i })) });
    return Promise.resolve({ data: plan });
  });
  vi.mocked(suggestStopName).mockReset().mockResolvedValue('Squarre Land');
  vi.mocked(snapToRoads).mockReset().mockResolvedValue([[124.2, 8.2], [124.3, 8.3]]);
});

async function open() {
  const router = createMemoryRouter(
    [
      { path: '/routes', element: <><RouteBuilder /><Link to="/else">Somewhere else</Link></> },
      { path: '/else', element: <p>Other page</p> },
      { path: '/fares', element: <p>Fares page</p> },
    ],
    { initialEntries: ['/routes'] },
  );
  render(<RouterProvider router={router} />);
  await screen.findByDisplayValue('Saray');
}
const placeOnMap = async (index = 3) => {
  await act(async () => onMap().onPlace(8.5, 124.5, index));
};

describe('saving', () => {
  it('sends the edited path with the ids its stops already have, in one request', async () => {
    await open();
    expect(saveButton()).toBeDisabled();
    fireEvent.change(screen.getByLabelText('Name of stop 2'), { target: { value: 'Saray Market' } });
    fireEvent.click(saveButton());
    await screen.findByText(/^Saved\. Phones get it/);
    expect(put).toHaveBeenCalledTimes(1);
    const [url, body] = put.mock.calls[0] as [string, { paths: { id: number; revision: string; points: ServerPoint[] }[] }];
    expect(url).toBe('/routes/1/plan');
    expect(body.paths).toHaveLength(1);
    expect(body.paths[0]).toMatchObject({ id: 11, revision: 'r1' });
    expect(body.paths[0].points.map((p) => [p.id, p.name])).toEqual([[1, 'Tibanga'], [2, 'Saray Market'], [3, 'Pala-o']]);
    expect(body.paths[0].points[0]).not.toHaveProperty('key');
    expect(saveButton()).toBeDisabled();
  });

  it('does not send a path with a blank name or fewer than two stops', async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Name of stop 2'), { target: { value: '  ' } });
    fireEvent.click(saveButton());
    expect(await screen.findByRole('alert')).toHaveTextContent('Stop 2 needs a name.');
    click(/^Undo/);
    click(/^Remove stop 1/);
    click(/^Remove stop 1/);
    fireEvent.click(saveButton());
    expect(await screen.findByRole('alert')).toHaveTextContent('at least two stops');
    expect(put).not.toHaveBeenCalled();
  });

  it('keeps the edit and says so when saving fails', async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Name of stop 2'), { target: { value: 'New name' } });
    put.mockRejectedValueOnce(new Error('network'));
    fireEvent.click(saveButton());
    expect(await screen.findByRole('alert')).toHaveTextContent('Nothing was changed on the server');
    expect(names()).toEqual(['Tibanga', 'New name', 'Pala-o']);
    expect(saveButton()).toBeEnabled();
  });

  it('asks before removing a stop that trips use, then sends the confirmation', async () => {
    await open();
    put.mockRejectedValueOnce({ response: { status: 409, data: { error: 'x', stops_in_use: [{ id: 2, name: 'Saray', trips: 7, open_trips: 1 }] } } });
    click('Remove stop 2, Saray');
    fireEvent.click(saveButton());
    const dialog = await screen.findByRole('dialog', { name: 'Remove stops that have trips?' });
    expect(dialog).toHaveTextContent('Saray: 7 trips, 1 still open');
    fireEvent.click(within(dialog).getByRole('button', { name: 'Remove and save' }));
    await waitFor(() => expect(put).toHaveBeenCalledTimes(2));
    expect((put.mock.calls[1] as [string, { confirm: boolean }])[1].confirm).toBe(true);
    expect((put.mock.calls[0] as [string, { confirm: boolean }])[1].confirm).toBe(false);
    await screen.findByText(/^Saved/);
  });
});

describe('adding a stop', () => {
  it('does nothing on a map click until Add stop is pressed', async () => {
    await open();
    expect(onMap().placing).toBe(false);
    click('Add stop');
    expect(onMap().placing).toBe(true);
  });

  it('suggests a name, lets it be edited, and adds the stop where it was placed', async () => {
    await open();
    click('Add stop');
    await placeOnMap(1);
    const field = screen.getByLabelText('Name of the new stop');
    await waitFor(() => expect(field).toHaveValue('Squarre Land'));
    expect(screen.getByRole('link', { name: 'Names © OpenStreetMap' })).toHaveAttribute('href', 'https://www.openstreetmap.org/copyright');
    expect(names()).toHaveLength(3);
    fireEvent.change(field, { target: { value: 'Squarre Land Gate' } });
    click('Add here');
    expect(names()).toEqual(['Tibanga', 'Squarre Land Gate', 'Saray', 'Pala-o']);
    expect(suggestStopName).toHaveBeenCalledTimes(1);
  });

  it('makes a repeated name distinct', async () => {
    vi.mocked(suggestStopName).mockResolvedValue('Saray');
    await open();
    click('Add stop');
    await placeOnMap();
    await waitFor(() => expect(screen.getByLabelText('Name of the new stop')).toHaveValue('Saray 2'));
  });

  it.each([
    ['finds nothing', () => Promise.resolve(null), 'No name found'],
    ['fails', () => Promise.reject(new Error('down')), 'did not work'],
  ])('leaves the field empty and requires a name when the lookup %s', async (_what, answer, note) => {
    vi.mocked(suggestStopName).mockImplementation(answer);
    await open();
    click('Add stop');
    await placeOnMap();
    expect(await screen.findByText(new RegExp(note))).toBeInTheDocument();
    expect(screen.getByLabelText('Name of the new stop')).toHaveValue('');
    expect(screen.getByRole('button', { name: 'Add here' })).toBeDisabled();
  });

  it('never replaces what the person typed with a late answer', async () => {
    let answer!: (name: string) => void;
    vi.mocked(suggestStopName).mockReturnValue(new Promise((r) => (answer = r)));
    await open();
    click('Add stop');
    await placeOnMap();
    fireEvent.change(screen.getByLabelText('Name of the new stop'), { target: { value: 'Mine' } });
    await act(async () => answer('Squarre Land'));
    expect(screen.getByLabelText('Name of the new stop')).toHaveValue('Mine');
  });
});

describe('shaping points', () => {
  it('come from bending the line, have no number or name, and are not looked up', async () => {
    await open();
    await act(async () => onMap().onBend(1, 8.21, 124.21));
    expect(names()).toEqual(['Tibanga', 'Saray', 'Pala-o']);
    expect(screen.getByText('Shaping point')).toBeInTheDocument();
    expect(onMap().points.map((p) => p.kind)).toEqual(['stop', 'shape', 'stop', 'stop']);
    expect(suggestStopName).not.toHaveBeenCalled();
  });

  it('replace a stop that was never one, as a new point without the stop id', async () => {
    await open();
    click('Show stop 2, Saray on the map');
    click('Not a stop: make it a shaping point');
    expect(names()).toEqual(['Tibanga', 'Pala-o']);
    expect(onMap().points[1]).toMatchObject({ kind: 'shape', name: '' });
    expect(onMap().points[1].id).toBeUndefined();
  });
});

describe('moving a stop', () => {
  it('offers a new name, and renames only when accepted', async () => {
    await open();
    await act(async () => onMap().onMove('s2', 8.9, 124.9));
    expect(await screen.findByText(/Rename it to “Squarre Land”/)).toBeInTheDocument();
    expect(names()).toEqual(['Tibanga', 'Saray', 'Pala-o']);
    click('Keep the name');
    expect(names()[1]).toBe('Saray');
    await act(async () => onMap().onMove('s2', 8.8, 124.8));
    await screen.findByText(/Rename it to/);
    click('Rename');
    expect(names()[1]).toBe('Squarre Land');
    expect(onMap().points[1].id).toBe(2);
  });
});

describe('the list', () => {
  it('selects the point on the map', async () => {
    await open();
    click('Show stop 3, Pala-o on the map');
    expect(onMap().selectedKey).toBe('s3');
    expect(onMap().view.latitude).toBeCloseTo(8.23);
  });

  it('undoes one step at a time, with typing counted as one', async () => {
    await open();
    expect(screen.getByRole('button', { name: 'Undo' })).toBeDisabled();
    const field = () => screen.getByLabelText('Name of stop 1');
    fireEvent.change(field(), { target: { value: 'T' } });
    fireEvent.change(field(), { target: { value: 'Ti' } });
    click('Remove stop 3, Pala-o');
    click('Undo');
    expect(names()).toEqual(['Ti', 'Saray', 'Pala-o']);
    click('Undo');
    expect(names()).toEqual(['Tibanga', 'Saray', 'Pala-o']);
    expect(saveButton()).toBeDisabled();
  });
});

describe('unsaved changes', () => {
  const dirty = async () => {
    await open();
    fireEvent.change(screen.getByLabelText('Name of stop 1'), { target: { value: 'Changed' } });
  };
  const ask = () => screen.findByRole('dialog', { name: 'Unsaved changes' });

  it('switches freely when nothing changed', async () => {
    await open();
    click('Inbound');
    expect(names()).toEqual(['Pala-o', 'Tibanga']);
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it('asks on a path switch: keep editing, discard, or save first', async () => {
    await dirty();
    click('Inbound');
    fireEvent.click(within(await ask()).getByRole('button', { name: 'Keep editing' }));
    expect(names()[0]).toBe('Changed');
    click('Inbound');
    fireEvent.click(within(await ask()).getByRole('button', { name: 'Save' }));
    await waitFor(() => expect(names()).toEqual(['Pala-o', 'Tibanga']));
    expect(put).toHaveBeenCalledTimes(1);
    fireEvent.click(screen.getByRole('button', { name: /^Primary/ }));
    expect(names()[0]).toBe('Changed');
  });

  it('asks on a route switch, and discarding goes on without saving', async () => {
    await dirty();
    fireEvent.change(screen.getByLabelText('Route'), { target: { value: '2' } });
    fireEvent.click(within(await ask()).getByRole('button', { name: 'Discard changes' }));
    expect(await screen.findByText(/No stops yet/)).toBeInTheDocument();
    expect(put).not.toHaveBeenCalled();
  });

  it('asks before leaving the page, and stays when saving fails', async () => {
    await dirty();
    fireEvent.click(screen.getByText('Somewhere else'));
    put.mockRejectedValueOnce(new Error('network'));
    fireEvent.click(within(await ask()).getByRole('button', { name: 'Save' }));
    expect(await screen.findByRole('alert')).toHaveTextContent('Could not save');
    expect(screen.queryByText('Other page')).toBeNull();
    fireEvent.click(screen.getByText('Somewhere else'));
    fireEvent.click(within(await ask()).getByRole('button', { name: 'Discard changes' }));
    expect(await screen.findByText('Other page')).toBeInTheDocument();
  });

  it('asks the browser to warn before closing the tab, only while something is unsaved', async () => {
    await open();
    const closing = () => {
      const e = new Event('beforeunload', { cancelable: true });
      window.dispatchEvent(e);
      return e.defaultPrevented;
    };
    expect(closing()).toBe(false);
    fireEvent.change(screen.getByLabelText('Name of stop 1'), { target: { value: 'Changed' } });
    expect(closing()).toBe(true);
  });
});

describe('what the page says', () => {
  it('names the path the phones use, on that path and on the others', async () => {
    await open();
    expect(screen.getByText('The phones use this path.')).toBeInTheDocument();
    click('Inbound');
    expect(screen.getByText('Not sent to the phones. They use only "Primary".')).toBeInTheDocument();
  });

  it('has no fare fields, only a link to the page that sets fares', async () => {
    await open();
    expect(screen.queryByText(/Base Fare/i)).toBeNull();
    expect(screen.getByRole('link', { name: 'Fare & LTFRB' })).toHaveAttribute('href', '/fares');
  });

  it('says when the road service fails, and tries again on request', async () => {
    vi.mocked(snapToRoads).mockRejectedValue(new Error('down'));
    await open();
    expect(await screen.findByText(/straight lines are drawn/, undefined, { timeout: 3000 })).toBeInTheDocument();
    expect(onMap().line).toBeNull();
    vi.mocked(snapToRoads).mockResolvedValue([[124.2, 8.2], [124.3, 8.3]]);
    click('Try again');
    await waitFor(() => expect(screen.queryByText(/straight lines are drawn/)).toBeNull(), { timeout: 3000 });
    expect(onMap().line).toHaveLength(2);
  });
});
