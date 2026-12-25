import { useCallback, useEffect, useRef, useState, type FormEvent } from 'react';
import { Link, useBlocker } from 'react-router-dom';
import { DndContext, KeyboardSensor, PointerSensor, closestCenter, useSensor, useSensors, type DragEndEvent } from '@dnd-kit/core';
import { SortableContext, arrayMove, sortableKeyboardCoordinates, verticalListSortingStrategy } from '@dnd-kit/sortable';
import { MapPin, Plus, Save, Smartphone, Spline, Trash2, Undo2, X } from 'lucide-react';
import { api } from '../lib/api';
import { loadErrorMessage } from '../lib/loadError';
import { suggestStopName } from '../lib/placeName';
import { lineKey, snapToRoads } from '../lib/roadSnap';
import {
  DEFAULT_RADIUS_M, distinctName, draftOf, draftProblem, hasTwin, phonePathAfterSave, pointsToSend, sameDraft,
  type Draft, type DraftPoint, type LonLat, type Plan,
} from '../lib/routeDraft';
import LoadError from '../components/LoadError';
import Modal from '../components/Modal';
import PointRow from '../components/route/PointRow';
import RouteMap, { type View } from '../components/route/RouteMap';
import ScheduleEditor from '../components/route/ScheduleEditor';
import Switch from '../components/route/Switch';

interface RouteItem { id: number; name: string }
interface StopInUse { id: number; name: string; trips: number; open_trips: number }

/** A stop that has a place on the map but is not on the path yet: it still needs its name. */
interface Pending { lat: number; lon: number; index: number; name: string; typed: boolean; looking: boolean; note: string | null }

type Dialog =
  | { kind: 'name'; what: 'route' | 'path' }
  | { kind: 'delete'; what: 'route' | 'path'; name: string; id: number }
  | { kind: 'inUse'; stops: StopInUse[] }
  /** Leaving unsaved changes. `go` gets the plan as it is after the choice: saved, or as it was. */
  | { kind: 'leave'; go: (plan: Plan) => void };

const EMPTY: Draft = { points: [], schedule: null };
const START: View = { longitude: 124.24, latitude: 8.22, zoom: 12 };
const quiet = { padding: '6px 10px', borderRadius: 'var(--radius)', background: 'transparent', color: 'var(--text-primary)', border: '1px solid var(--border)', font: 'inherit', fontSize: 13, cursor: 'pointer', display: 'inline-flex', alignItems: 'center', gap: 6 } as const;
const on = { ...quiet, background: 'var(--accent)', color: 'var(--bg-dark)', borderColor: 'var(--accent)', fontWeight: 600 } as const;
const input = { padding: '8px 10px', borderRadius: 'var(--radius)', background: 'var(--bg-dark)', color: 'var(--text-primary)', border: '1px solid var(--border-strong)', font: 'inherit' } as const;
const small = { fontSize: 12, color: 'var(--text-secondary)' } as const;

const errorText = (err: unknown, fallback: string): string =>
  (err as { response?: { data?: { error?: string } } })?.response?.data?.error ?? fallback;

/** The view that shows all the points, for a map of about 500 pixels or more. */
function fit(points: { lat: number; lon: number }[], view: View): View {
  if (points.length === 0) return view;
  const range = (v: number[]) => [Math.min(...v), Math.max(...v)];
  const [south, north] = range(points.map((p) => p.lat));
  const [west, east] = range(points.map((p) => p.lon));
  const span = Math.max(north - south, east - west, 0.002);
  // The world is 512 pixels wide at zoom 0 and doubles with each step.
  const zoom = Math.min(16, Math.log2((360 * 500) / (512 * span)));
  return { latitude: (south + north) / 2, longitude: (west + east) / 2, zoom };
}

export default function RouteBuilder() {
  const [routes, setRoutes] = useState<RouteItem[] | null>(null);
  const [plan, setPlan] = useState<Plan | null>(null);
  const [pathId, setPathId] = useState<number | null>(null);
  const [draft, setDraft] = useState<Draft>(EMPTY);
  const [history, setHistory] = useState<{ draft: Draft; tag: string | null }[]>([]);
  const [selected, setSelected] = useState<string | null>(null);
  const [placing, setPlacing] = useState<'stop' | 'shape' | null>(null);
  const [pending, setPending] = useState<Pending | null>(null);
  const [offer, setOffer] = useState<{ key: string; name: string } | null>(null);
  const [view, setView] = useState<View>(START);
  const [snapping, setSnapping] = useState(true);
  const [snap, setSnap] = useState<{ key: string; line: LonLat[] | null }>({ key: '', line: null });
  const [snapTry, setSnapTry] = useState(0);
  const [otherLines, setOtherLines] = useState<Record<string, LonLat[]>>({});
  const [dialog, setDialog] = useState<Dialog | null>(null);
  const [dialogName, setDialogName] = useState('');
  const [saving, setSaving] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [message, setMessage] = useState<{ text: string; bad: boolean; stale?: boolean } | null>(null);
  const newKeys = useRef(0);
  const lookup = useRef<AbortController | null>(null);

  const path = plan?.paths.find((p) => p.id === pathId) ?? null;
  const saved = path ? draftOf(path) : EMPTY;
  const dirty = path !== null && !sameDraft(draft, saved);
  const stops = draft.points.filter((p) => p.kind === 'stop');
  const problem = path ? draftProblem(draft, path.points.length) : null;

  // --- Loading and switching ---------------------------------------------------------------------

  /** Opens a path of `from`, dropping whatever was being edited. */
  const openPath = useCallback((from: Plan, id: number | null) => {
    const next = from.paths.find((p) => p.id === id) ?? from.paths[0] ?? null;
    lookup.current?.abort();
    setPlan(from);
    setPathId(next?.id ?? null);
    setDraft(next ? draftOf(next) : EMPTY);
    setHistory([]);
    setSelected(null);
    setPlacing(null);
    setPending(null);
    setOffer(null);
  }, []);

  const loadPlan = useCallback(
    async (routeId: number, openPathId: number | null = null) => {
      try {
        const { data } = await api.get<Plan>(`/routes/${routeId}/plan`);
        openPath(data, openPathId);
        setView((v) => fit(data.paths.flatMap((p) => p.points), v));
        setLoadError(null);
        setMessage(null);
        return data;
      } catch (err) {
        setLoadError(loadErrorMessage(err, 'this route'));
        return null;
      }
    },
    [openPath],
  );

  const loadRoutes = useCallback(async () => {
    try {
      const { data } = await api.get<RouteItem[]>('/routes');
      setRoutes(data);
      setLoadError(null);
      if (data.length > 0) await loadPlan(data[0].id);
    } catch (err) {
      setLoadError(loadErrorMessage(err, 'the routes'));
    }
  }, [loadPlan]);

  useEffect(() => {
    void Promise.resolve().then(loadRoutes);
    return () => lookup.current?.abort();
  }, [loadRoutes]);

  // --- Unsaved changes ---------------------------------------------------------------------------

  /** Runs `go` now, or after asking when it would throw away unsaved changes. */
  const leaving = (go: (plan: Plan) => void) => {
    if (dirty || pending) setDialog({ kind: 'leave', go });
    else if (plan) go(plan);
  };

  const unsaved = dirty || pending !== null;
  const blocker = useBlocker(({ currentLocation, nextLocation }) => unsaved && currentLocation.pathname !== nextLocation.pathname);
  useEffect(() => {
    if (!unsaved) return;
    const ask = (e: BeforeUnloadEvent) => e.preventDefault();
    window.addEventListener('beforeunload', ask);
    return () => window.removeEventListener('beforeunload', ask);
  }, [unsaved]);

  // --- Editing -----------------------------------------------------------------------------------

  /** Every change goes through here, so every change can be undone. Edits with the same tag count as one. */
  const edit = (next: Partial<Draft>, tag: string | null = null) => {
    if (!tag || history.at(-1)?.tag !== tag) setHistory([...history.slice(-99), { draft, tag }]);
    setDraft({ ...draft, ...next });
    setMessage(null);
  };
  const undo = () => {
    const last = history.at(-1);
    if (!last) return;
    setDraft(last.draft);
    setHistory(history.slice(0, -1));
    setOffer(null);
  };
  const change = (key: string, patch: Partial<DraftPoint>, tag: string | null = null) =>
    edit({ points: draft.points.map((p) => (p.key === key ? { ...p, ...patch } : p)) }, tag);
  const insert = (index: number, p: Omit<DraftPoint, 'key' | 'radius_m'>) => {
    const key = `n${++newKeys.current}`;
    edit({ points: draft.points.toSpliced(index, 0, { ...p, key, radius_m: DEFAULT_RADIUS_M }) });
    setSelected(key);
  };
  const remove = (key: string) => {
    edit({ points: draft.points.filter((p) => p.key !== key) });
    if (offer?.key === key) setOffer(null);
  };
  /** A new shaping point in the stop's place: the stop itself is removed, so its id is never reused for something else. */
  const makeShape = (p: DraftPoint) => {
    const key = `n${++newKeys.current}`;
    edit({ points: draft.points.map((x) => (x.key === p.key ? { key, kind: 'shape', name: '', lat: p.lat, lon: p.lon, radius_m: DEFAULT_RADIUS_M } : x)) });
    setSelected(key);
  };

  /** One name lookup for a pin that was just put down. A newer pin cancels it. */
  const findName = (lat: number, lon: number, found: (name: string | null) => void, failed: () => void = () => undefined) => {
    lookup.current?.abort();
    const mine = new AbortController();
    lookup.current = mine;
    suggestStopName(lat, lon, mine.signal).then(
      (name) => !mine.signal.aborted && found(name),
      () => !mine.signal.aborted && failed(),
    );
  };

  const place = (lat: number, lon: number, index: number) => {
    if (placing === 'shape') return insert(index, { kind: 'shape', name: '', lat, lon });
    const typed = pending?.typed ?? false;
    setPending({ lat, lon, index, typed, name: typed ? pending!.name : '', looking: true, note: null });
    const taken = stops.map((s) => s.name);
    const done = (name: string | null, note: string | null) =>
      setPending((p) => p && { ...p, looking: false, note, name: p.typed || !name ? p.name : distinctName(name, taken) });
    findName(
      lat,
      lon,
      (name) => done(name, name ? null : 'No name found for this spot. Type one.'),
      () => done(null, 'The name lookup did not work. Type a name.'),
    );
  };

  const addPending = (e: FormEvent) => {
    e.preventDefault();
    if (!pending || pending.name.trim() === '') return;
    lookup.current?.abort();
    insert(pending.index, { kind: 'stop', name: distinctName(pending.name, stops.map((s) => s.name)), lat: pending.lat, lon: pending.lon });
    setPending(null);
  };
  const dropPending = () => {
    lookup.current?.abort();
    setPending(null);
  };

  const move = (key: string, lat: number, lon: number) => {
    const point = draft.points.find((p) => p.key === key);
    if (!point) return;
    change(key, { lat, lon });
    setSelected(key);
    setOffer(null);
    // The add form has its own lookup running or shown; moving another pin must not cancel it.
    if (point.kind !== 'stop' || pending) return;
    const taken = stops.filter((s) => s.key !== key).map((s) => s.name);
    // Only an offer: with no answer the stop keeps its name.
    findName(lat, lon, (name) => {
      if (name && distinctName(name, taken) !== point.name) setOffer({ key, name: distinctName(name, taken) });
    });
  };

  const sensors = useSensors(
    useSensor(PointerSensor, { activationConstraint: { distance: 4 } }),
    useSensor(KeyboardSensor, { coordinateGetter: sortableKeyboardCoordinates }),
  );
  const reorder = ({ active, over }: DragEndEvent) => {
    if (!over || active.id === over.id) return;
    const at = (id: unknown) => draft.points.findIndex((p) => p.key === id);
    edit({ points: arrayMove(draft.points, at(active.id), at(over.id)) });
  };

  const selectFromList = (p: DraftPoint) => {
    setSelected(p.key);
    setView((v) => ({ ...v, latitude: p.lat, longitude: p.lon }));
  };

  // --- Saving ------------------------------------------------------------------------------------

  /** Saves the path. Returns the saved plan, or null when it was not saved (the reason is on screen). */
  const save = async (confirm = false): Promise<Plan | null> => {
    if (!plan || !path) return null;
    if (pending) {
      setMessage({ text: 'Finish adding the new stop, or cancel it, then save.', bad: true });
      return null;
    }
    if (problem) {
      setMessage({ text: problem, bad: true });
      return null;
    }
    setSaving(true);
    setMessage(null);
    try {
      const body = { confirm, paths: [{ id: path.id, revision: path.revision, points: pointsToSend(draft), schedule: draft.schedule }] };
      const { data } = await api.put<Plan>(`/routes/${plan.route.id}/plan`, body);
      openPath(data, path.id);
      setMessage({ text: data.phone_path_id === path.id ? 'Saved. Phones get it the next time they refresh their fares.' : 'Saved.', bad: false });
      return data;
    } catch (err) {
      const refused = (err as { response?: { data?: { stops_in_use?: StopInUse[]; stale?: boolean } } })?.response?.data;
      if (refused?.stops_in_use) setDialog({ kind: 'inUse', stops: refused.stops_in_use });
      else setMessage({ text: errorText(err, 'Could not save. Nothing was changed on the server. Try again.'), bad: true, stale: refused?.stale });
      return null;
    } finally {
      setSaving(false);
    }
  };

  // --- Dialogs -----------------------------------------------------------------------------------

  const { state: blocked, reset: stay } = blocker;
  const closeDialog = useCallback(() => {
    setDialog(null);
    setDialogName('');
    if (blocked === 'blocked') stay?.();
  }, [blocked, stay]);

  const leave = blocker.state === 'blocked' ? () => blocker.proceed() : dialog?.kind === 'leave' ? dialog.go : null;
  const saveAndLeave = async () => {
    const go = leave;
    const after = await save();
    if (after && go) {
      setDialog(null);
      go(after);
    } else {
      // Not saved: stay here. A question about stops in use replaces this dialog.
      setDialog((d) => (d?.kind === 'leave' ? null : d));
      if (blocker.state === 'blocked') blocker.reset();
    }
  };

  const create = async (e: FormEvent) => {
    e.preventDefault();
    const name = dialogName.trim();
    if (!name || dialog?.kind !== 'name') return;
    const what = dialog.what;
    try {
      if (what === 'route') {
        const { data: route } = await api.post<RouteItem>('/routes', { name });
        setRoutes([...(routes ?? []), route]);
        await api.post(`/routes/${route.id}/paths`, { name: 'Primary', color: '#00d4ff' });
        await loadPlan(route.id);
      } else {
        const color = `#${Math.floor(Math.random() * 0xffffff).toString(16).padStart(6, '0')}`;
        const { data: made } = await api.post<{ id: number }>(`/routes/${plan!.route.id}/paths`, { name, color });
        await loadPlan(plan!.route.id, made.id);
      }
    } catch (err) {
      setMessage({ text: errorText(err, `Could not create the ${what}.`), bad: true });
    }
    closeDialog();
  };

  const destroy = async () => {
    if (dialog?.kind !== 'delete' || !plan) return;
    const { what, id } = dialog;
    try {
      if (what === 'route') {
        await api.delete(`/routes/${id}`);
        const rest = (routes ?? []).filter((r) => r.id !== id);
        setRoutes(rest);
        if (rest.length > 0) await loadPlan(rest[0].id);
        else {
          setPlan(null);
          setPathId(null);
          setDraft(EMPTY);
          setHistory([]);
          setPending(null);
        }
      } else {
        await api.delete(`/routes/${plan.route.id}/paths/${id}`);
        await loadPlan(plan.route.id);
      }
    } catch (err) {
      setMessage({ text: errorText(err, `Could not delete the ${what}.`), bad: true });
    }
    closeDialog();
  };

  // --- Lines on the map --------------------------------------------------------------------------

  const key = lineKey(draft.points);
  const wantSnap = snapping && draft.points.length > 1;
  useEffect(() => {
    if (!wantSnap) return;
    let current = true;
    const timer = setTimeout(() => {
      snapToRoads(key).then(
        (line) => current && setSnap({ key, line }),
        () => current && setSnap({ key, line: null }),
      );
    }, 800);
    return () => {
      current = false;
      clearTimeout(timer);
    };
  }, [key, wantSnap, snapTry]);
  const line = wantSnap && snap.key === key ? snap.line : null;
  const snapFailed = wantSnap && snap.key === key && snap.line === null;

  // The other paths, one request after another: the routing server is shared and free.
  useEffect(() => {
    let current = true;
    void (async () => {
      for (const p of plan?.paths ?? []) {
        if (p.id === pathId || p.points.length < 2) continue;
        const k = lineKey(p.points);
        const road = await snapToRoads(k).catch(() => null);
        if (!current) return;
        if (road) setOtherLines((all) => ({ ...all, [k]: road }));
      }
    })();
    return () => {
      current = false;
    };
  }, [plan, pathId]);
  const others = (plan?.paths ?? [])
    .filter((p) => p.id !== pathId && p.points.length > 1)
    .map((p) => ({ id: p.id, color: p.color, line: otherLines[lineKey(p.points)] ?? p.points.map((x): LonLat => [x.lon, x.lat]) }));

  // --- What the phones use -----------------------------------------------------------------------

  const nameOf = (id: number | null) => plan?.paths.find((p) => p.id === id)?.name;
  const phoneNext = plan && path ? phonePathAfterSave(plan, path.id, draft) : null;
  const phoneNote = !plan || !path ? null
    : phoneNext !== plan.phone_path_id && phoneNext !== null && plan.phone_path_id !== null
      ? { warn: true, text: `Saving this makes the phones use "${nameOf(phoneNext)}" instead of "${nameOf(plan.phone_path_id)}".` }
      : phoneNext === path.id
        ? { warn: false, text: 'The phones use this path.' }
        : phoneNext === null
          ? { warn: false, text: plan.pathless_stops > 0 ? 'The phones use older stops that are not on any path.' : 'No path has stops yet, so the phones have none.' }
          : { warn: false, text: `Not sent to the phones. They use only "${nameOf(phoneNext)}".` };

  if (routes === null) {
    return (
      <div style={{ padding: 24, display: 'grid', gap: 12 }}>
        <LoadError message={loadError} onRetry={loadRoutes} />
        {!loadError && <p style={{ color: 'var(--text-secondary)' }}>Loading routes…</p>}
      </div>
    );
  }

  return (
    <div className="route-builder" inert={saving}>
      <div className="glass-panel route-side">
        <div style={{ padding: '16px 24px', borderBottom: '1px solid var(--border)' }}>
          <h2 style={{ fontSize: 20, fontWeight: 600, marginBottom: 12 }}>Route Builder</h2>
          <div style={{ display: 'flex', gap: 8 }}>
            <select
              aria-label="Route"
              value={plan?.route.id ?? ''}
              onChange={(e) => {
                const id = Number(e.target.value);
                leaving(() => void loadPlan(id));
              }}
              style={{ ...input, flex: 1, minWidth: 0 }}
            >
              {routes.length === 0 && <option value="">No routes yet</option>}
              {routes.map((r) => <option key={r.id} value={r.id}>{r.name}</option>)}
            </select>
            <button type="button" style={quiet} onClick={() => (plan ? leaving(() => setDialog({ kind: 'name', what: 'route' })) : setDialog({ kind: 'name', what: 'route' }))}>
              New
            </button>
            {plan && (
              <button type="button" aria-label="Delete route" style={{ ...quiet, color: 'var(--danger)' }} onClick={() => setDialog({ kind: 'delete', what: 'route', name: plan.route.name, id: plan.route.id })}>
                <Trash2 size={16} />
              </button>
            )}
          </div>
        </div>

        {loadError && <div style={{ padding: 12 }}><LoadError message={loadError} onRetry={loadRoutes} /></div>}

        {plan && (
          <div style={{ padding: '12px 24px', borderBottom: '1px solid var(--border)', display: 'grid', gap: 8 }}>
            <div role="group" aria-label="Paths" style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              {plan.paths.map((p) => {
                const active = p.id === pathId;
                return (
                  <span key={p.id} style={{ ...quiet, padding: '4px 10px', gap: 6, cursor: 'default', background: active ? 'var(--bg-hover)' : 'transparent', borderColor: active ? 'var(--border-strong)' : 'var(--border)' }}>
                    {/* The path's own colour, the same one its line has on the map. */}
                    <span aria-hidden="true" style={{ width: 8, height: 8, borderRadius: 2, background: p.color }} />
                    <button
                      type="button"
                      aria-pressed={active}
                      onClick={() => !active && leaving((now) => openPath(now, p.id))}
                      style={{ background: 'transparent', border: 'none', color: active ? 'var(--text-primary)' : 'var(--text-secondary)', font: 'inherit', fontSize: 12, fontWeight: active ? 600 : 400, cursor: 'pointer', display: 'inline-flex', alignItems: 'center', gap: 6 }}
                    >
                      {p.name}
                      {p.id === plan.phone_path_id && (
                        <span style={{ display: 'inline-flex', alignItems: 'center', gap: 3, fontWeight: 400, color: 'var(--text-secondary)' }}>
                          <Smartphone size={12} aria-hidden="true" /> phones
                        </span>
                      )}
                    </button>
                    {active && plan.paths.length > 1 && p.name !== 'Primary' && (
                      <button type="button" aria-label={`Delete path ${p.name}`} onClick={() => setDialog({ kind: 'delete', what: 'path', name: p.name, id: p.id })} style={{ background: 'transparent', border: 'none', color: 'var(--text-secondary)', cursor: 'pointer', display: 'grid' }}>
                        <X size={14} />
                      </button>
                    )}
                  </span>
                );
              })}
              <button type="button" onClick={() => leaving(() => setDialog({ kind: 'name', what: 'path' }))} style={{ ...quiet, padding: '4px 10px', fontSize: 12, borderStyle: 'dashed', color: 'var(--text-secondary)' }}>
                <Plus size={14} aria-hidden="true" /> Add path
              </button>
            </div>
            {phoneNote && <p style={{ ...small, color: phoneNote.warn ? 'var(--warning)' : 'var(--text-secondary)' }}>{phoneNote.text}</p>}
          </div>
        )}

        {path && (
          <>
            <div style={{ padding: '12px 24px', borderBottom: '1px solid var(--border)', display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button type="button" aria-pressed={placing === 'stop'} style={placing === 'stop' ? on : quiet} onClick={() => setPlacing(placing === 'stop' ? null : 'stop')}>
                <MapPin size={14} aria-hidden="true" /> Add stop
              </button>
              <button
                type="button"
                aria-pressed={placing === 'shape'}
                style={placing === 'shape' ? on : quiet}
                onClick={() => {
                  dropPending();
                  setPlacing(placing === 'shape' ? null : 'shape');
                }}
              >
                <Spline size={14} aria-hidden="true" /> Add shaping point
              </button>
              <button type="button" style={{ ...quiet, opacity: history.length ? 1 : 0.5 }} disabled={history.length === 0} onClick={undo}>
                <Undo2 size={14} aria-hidden="true" /> Undo
              </button>
              {placing && !pending && (
                <p role="status" style={{ ...small, width: '100%' }}>
                  {placing === 'stop' ? 'Click the map where the stop is. On the line, it goes between its neighbours.' : 'Click the map to bend the line there. Phones never see shaping points.'}
                </p>
              )}
            </div>

            {pending && (
              <form onSubmit={addPending} aria-label="New stop" style={{ padding: '12px 24px', borderBottom: '1px solid var(--border)', display: 'grid', gap: 8, background: 'var(--bg-hover)' }}>
                <label style={{ display: 'grid', gap: 4, fontSize: 13 }}>
                  Name of the new stop
                  <input
                    autoFocus
                    value={pending.name}
                    maxLength={100}
                    placeholder={pending.looking ? 'Looking up a name…' : 'For example, Tibanga Highway'}
                    onChange={(e) => setPending({ ...pending, name: e.target.value, typed: e.target.value !== '' })}
                    style={input}
                  />
                </label>
                {pending.note && <p role="status" style={small}>{pending.note}</p>}
                <div style={{ display: 'flex', gap: 8, alignItems: 'center' }}>
                  <button type="submit" className="btn-primary" style={{ padding: '6px 14px', fontSize: 13 }} disabled={pending.name.trim() === ''}>Add here</button>
                  <button type="button" style={quiet} onClick={dropPending}>Cancel</button>
                  <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noreferrer" style={{ ...small, marginLeft: 'auto' }}>Names © OpenStreetMap</a>
                </div>
              </form>
            )}

            {offer && draft.points.some((p) => p.key === offer.key) && (
              <div role="status" style={{ padding: '12px 24px', borderBottom: '1px solid var(--border)', display: 'grid', gap: 8, background: 'var(--bg-hover)', fontSize: 13 }}>
                <p>
                  You moved “{draft.points.find((p) => p.key === offer.key)!.name}”. Rename it to “{offer.name}”?{' '}
                  <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noreferrer" style={small}>© OpenStreetMap</a>
                </p>
                <div style={{ display: 'flex', gap: 8 }}>
                  <button type="button" style={quiet} onClick={() => { change(offer.key, { name: offer.name }); setOffer(null); }}>Rename</button>
                  <button type="button" style={quiet} onClick={() => setOffer(null)}>Keep the name</button>
                </div>
              </div>
            )}

            <div style={{ flex: 1, minHeight: 160, overflowY: 'auto' }}>
              {draft.points.length === 0 ? (
                <p style={{ padding: 24, color: 'var(--text-secondary)' }}>No stops yet. Press Add stop, then click the map.</p>
              ) : (
                <DndContext sensors={sensors} collisionDetection={closestCenter} onDragEnd={reorder}>
                  <SortableContext items={draft.points.map((p) => p.key)} strategy={verticalListSortingStrategy}>
                    <ol aria-label="Stops in order">
                      {draft.points.map((p) => (
                        <PointRow
                          key={p.key}
                          point={p}
                          number={p.kind === 'stop' ? stops.indexOf(p) + 1 : null}
                          selected={p.key === selected}
                          twin={p.kind === 'stop' && hasTwin(p, draft.points)}
                          onSelect={() => selectFromList(p)}
                          onRename={(name) => change(p.key, { name }, `name:${p.key}`)}
                          onRadius={(radius_m) => change(p.key, { radius_m }, `radius:${p.key}`)}
                          onRemove={() => remove(p.key)}
                          onMakeShape={() => makeShape(p)}
                        />
                      ))}
                    </ol>
                  </SortableContext>
                </DndContext>
              )}
            </div>

            <ScheduleEditor schedule={draft.schedule} onChange={(schedule) => edit({ schedule }, schedule && draft.schedule ? 'schedule' : null)} />
            <p style={{ ...small, padding: '10px 24px' }}>
              Fares are set on the <Link to="/fares" style={{ color: 'var(--text-primary)' }}>Fare &amp; LTFRB</Link> page.
            </p>

            <div style={{ padding: '12px 24px 16px', borderTop: '1px solid var(--border)', display: 'grid', gap: 8 }}>
              {message ? (
                <p role={message.bad ? 'alert' : 'status'} style={{ fontSize: 13, color: message.bad ? 'var(--danger)' : 'var(--text-secondary)' }}>
                  {message.text}{' '}
                  {message.stale && (
                    <button type="button" style={{ ...quiet, padding: '2px 8px' }} onClick={() => void loadPlan(plan!.route.id, path.id)}>Discard mine and reload</button>
                  )}
                </p>
              ) : dirty ? (
                <p role="status" style={{ fontSize: 13, color: 'var(--warning)' }}>Unsaved changes{problem ? `. ${problem}` : ''}</p>
              ) : null}
              <button type="button" className="btn-primary" style={{ display: 'flex', justifyContent: 'center', alignItems: 'center', gap: 8 }} onClick={() => void save()} disabled={saving || !dirty}>
                <Save size={16} aria-hidden="true" /> {saving ? 'Saving…' : 'Save path'}
              </button>
            </div>
          </>
        )}
      </div>

      <div className="glass-panel route-map">
        <RouteMap
          view={view}
          onView={setView}
          points={draft.points}
          color={path?.color ?? '#ededed'}
          line={line}
          others={others}
          selectedKey={selected}
          placing={placing !== null && path !== null}
          pending={pending}
          onPlace={place}
          onSelect={setSelected}
          onMove={move}
          onBend={(index, lat, lon) => insert(index, { kind: 'shape', name: '', lat, lon })}
        />
        <div style={{ position: 'absolute', top: 12, left: 12, display: 'grid', gap: 8, justifyItems: 'start', maxWidth: 'calc(100% - 72px)' }}>
          <div className="glass-panel" style={{ padding: '6px 10px' }}>
            <Switch label="Follow roads" checked={snapping} onChange={setSnapping} />
          </div>
          {snapFailed && (
            <div role="alert" className="glass-panel" style={{ padding: '8px 12px', fontSize: 13, display: 'flex', gap: 10, alignItems: 'center', color: 'var(--warning)' }}>
              The road service did not answer, so straight lines are drawn. Saving still works.
              <button type="button" style={{ ...quiet, padding: '2px 8px' }} onClick={() => setSnapTry((n) => n + 1)}>Try again</button>
            </div>
          )}
        </div>
      </div>

      {leave && dialog?.kind !== 'inUse' && (
        <Modal title="Unsaved changes" onClose={closeDialog}>
          <p style={{ marginBottom: 16 }}>“{path?.name}” has changes that are not saved.</p>
          <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end', flexWrap: 'wrap' }}>
            <button type="button" style={quiet} onClick={closeDialog}>Keep editing</button>
            <button type="button" style={{ ...quiet, color: 'var(--danger)' }} onClick={() => { setDialog(null); leave(plan!); }}>Discard changes</button>
            <button type="button" className="btn-primary" style={{ padding: '6px 14px', fontSize: 13 }} onClick={() => void saveAndLeave()}>Save</button>
          </div>
        </Modal>
      )}
      {dialog?.kind === 'inUse' && (
        <Modal title="Remove stops that have trips?" onClose={closeDialog}>
          <ul style={{ paddingLeft: 18, marginBottom: 12 }}>
            {dialog.stops.map((s) => (
              <li key={s.id}>
                <strong>{s.name}</strong>: {s.trips} {s.trips === 1 ? 'trip' : 'trips'}{s.open_trips > 0 ? `, ${s.open_trips} still open` : ''}
              </li>
            ))}
          </ul>
          <p style={{ ...small, marginBottom: 16 }}>Reports keep showing the name for these trips. Phones stop offering the stop after they refresh their fares.</p>
          <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end' }}>
            <button type="button" style={quiet} onClick={closeDialog}>Keep editing</button>
            <button type="button" className="btn-primary" style={{ padding: '6px 14px', fontSize: 13 }} onClick={() => { closeDialog(); void save(true); }}>Remove and save</button>
          </div>
        </Modal>
      )}
      {dialog?.kind === 'name' && (
        <Modal title={dialog.what === 'route' ? 'New route' : 'New path'} onClose={closeDialog}>
          <form onSubmit={create} style={{ display: 'grid', gap: 16 }}>
            <label style={{ display: 'grid', gap: 6 }}>
              Name
              <input autoFocus value={dialogName} onChange={(e) => setDialogName(e.target.value)} style={input} />
            </label>
            {dialog.what === 'path' && <p style={small}>The phones are sent one path only: the oldest one that has stops.</p>}
            <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end' }}>
              <button type="button" style={quiet} onClick={closeDialog}>Cancel</button>
              <button type="submit" className="btn-primary" style={{ padding: '6px 14px', fontSize: 13 }} disabled={!dialogName.trim()}>Create</button>
            </div>
          </form>
        </Modal>
      )}
      {dialog?.kind === 'delete' && (
        <Modal title={`Delete the ${dialog.what} “${dialog.name}”?`} onClose={closeDialog}>
          <p style={{ marginBottom: 16 }}>
            {dialog.what === 'route' ? 'All its paths and stops go with it, and vehicles on it have no route.' : 'Its stops go with it.'} This cannot be undone. Reports keep the stop names of past trips.
          </p>
          <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end' }}>
            <button type="button" style={quiet} onClick={closeDialog}>Cancel</button>
            <button type="button" style={{ ...quiet, color: 'var(--danger)', borderColor: 'var(--danger)' }} onClick={() => void destroy()}>Delete</button>
          </div>
        </Modal>
      )}
    </div>
  );
}
