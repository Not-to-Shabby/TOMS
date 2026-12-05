import { useState, useEffect, useRef, useCallback } from 'react';
import { io } from 'socket.io-client';
import { api, API_BASE, tokenStore } from '../lib/api';
import { feedMessage, fixAge, lastUsedText, type FeedEvent } from '../lib/format';
import { FEED_EVENT_TYPES, feedTime } from '../lib/fleet';
import { attention, LINK_TEXT, pesoAmount, sortForBoard, statusText, totals, type FleetStatus, type LinkState } from '../lib/fleet';
import LoadError from '../components/LoadError';
import Modal from '../components/Modal';
import maplibregl from 'maplibre-gl';
import 'maplibre-gl/dist/maplibre-gl.css';

interface TickerEvent {
  id: string;
  message: string;
  /** When it happened (or, for a live row with no time, when it arrived). */
  at: string;
}

/** A line of the feed, as /audit/logs and the `new_event` socket event both describe it. */
type FeedRow = FeedEvent & { timestamp?: string | null; effective_at?: string | null; declared_destination_stop_id?: string | null };

const FEED_HISTORY = 20;

const LINK_COLOR: Record<LinkState, string> = {
  connecting: 'var(--text-secondary)',
  live: 'var(--text-secondary)',
  reconnecting: 'var(--warning)',
  offline: 'var(--danger)',
};

/** Marker border: neutral unless the vehicle is full or has gone quiet. */
function markerBorder(bus: FleetStatus): string {
  const a = attention(bus);
  return a === 'full' ? 'var(--danger)' : a === 'stale' ? 'var(--warning)' : 'var(--border-strong)';
}

function markerLabel(bus: FleetStatus): string {
  const status = statusText(bus);
  return `${bus.vehicle_id}, ${bus.occupancy_now} of ${bus.max_capacity} aboard${status ? `, ${status.toLowerCase()}` : ''}. Show details`;
}

function byId(rows: FleetStatus[]): Record<string, FleetStatus> {
  const out: Record<string, FleetStatus> = {};
  rows.forEach((row) => {
    out[row.vehicle_id] = row;
  });
  return out;
}

const figureLabel = { fontSize: 13, color: 'var(--text-secondary)' } as const;
const figureValue = { fontSize: 24, fontWeight: 600, marginTop: 2 } as const;

export default function DashboardHome() {
  const [fleet, setFleet] = useState<Record<string, FleetStatus>>({});
  const [loaded, setLoaded] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [link, setLink] = useState<LinkState>('connecting');
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [ticker, setTicker] = useState<TickerEvent[]>([]);
  // null while the history read is in flight; true once it has answered, false if it failed.
  const [historyLoaded, setHistoryLoaded] = useState<boolean | null>(null);
  // Ages ("2 min ago") are worked out at render, so render again now and then even when no data arrives.
  const [now, setNow] = useState(() => Date.now());

  const mapContainerRef = useRef<HTMLDivElement>(null);
  const mapRef = useRef<maplibregl.Map | null>(null);
  const markersRef = useRef<Record<string, maplibregl.Marker>>({});
  const tickerSeq = useRef(0);

  useEffect(() => {
    const t = setInterval(() => setNow(Date.now()), 30_000);
    return () => clearInterval(t);
  }, []);

  // Init MapLibre map once
  useEffect(() => {
    if (!mapContainerRef.current || mapRef.current) return;
    const map = new maplibregl.Map({
      container: mapContainerRef.current,
      style: 'https://basemaps.cartocdn.com/gl/dark-matter-gl-style/style.json',
      center: [124.2422, 8.2280],
      zoom: 12,
    });
    map.addControl(new maplibregl.NavigationControl(), 'top-right');
    mapRef.current = map;
    return () => {
      map.remove();
      mapRef.current = null;
      markersRef.current = {};
    };
  }, []);

  // Running vehicles with a position get a marker; the rest lose theirs.
  const updateMarkers = useCallback((currentFleet: Record<string, FleetStatus>) => {
    const map = mapRef.current;
    if (!map) return;

    Object.keys(markersRef.current).forEach((id) => {
      if (!currentFleet[id] || currentFleet[id].status !== 'Active') {
        markersRef.current[id].remove();
        delete markersRef.current[id];
      }
    });

    Object.values(currentFleet).forEach((bus) => {
      if (bus.status !== 'Active') return;
      if (!bus.current_lat || !bus.current_lon) return;
      const existing = markersRef.current[bus.vehicle_id];
      if (existing) {
        existing.setLngLat([bus.current_lon, bus.current_lat]);
        const el = existing.getElement();
        el.style.borderColor = markerBorder(bus);
        el.setAttribute('aria-label', markerLabel(bus));
        return;
      }
      // A real button, so the map's vehicles can be reached and opened from the keyboard too.
      const el = document.createElement('button');
      el.type = 'button';
      el.textContent = bus.vehicle_id;
      el.setAttribute('aria-label', markerLabel(bus));
      Object.assign(el.style, {
        background: 'var(--bg-card)',
        color: 'var(--text-primary)',
        padding: '4px 8px',
        borderRadius: 'var(--radius)',
        border: `1px solid ${markerBorder(bus)}`,
        fontFamily: 'var(--font-mono)',
        fontSize: '12px',
        fontWeight: '600',
        cursor: 'pointer',
      });
      const id = bus.vehicle_id;
      el.addEventListener('click', () => setSelectedId(id));
      markersRef.current[id] = new maplibregl.Marker({ element: el, anchor: 'bottom' })
        .setLngLat([bus.current_lon, bus.current_lat])
        .addTo(map);
    });
  }, []);

  useEffect(() => {
    updateMarkers(fleet);
  }, [fleet, updateMarkers]);

  const loadFleet = useCallback(() => {
    return api
      .get(`/fleet/status`)
      .then((res) => {
        setFleet(byId(res.data));
        setLoadError(null);
        setLoaded(true);
      })
      .catch((err) => {
        console.error('Failed to fetch fleet status', err);
        setLoadError('Could not load the fleet. The figures below may be missing or out of date.');
      });
  }, []);

  useEffect(() => {
    // 1. Fetch initial snapshot
    loadFleet();

    // The last few boardings, payments and returns from the audit log, so the feed opens with what
    // already happened today instead of empty. Live rows are added on top as they arrive.
    api
      .get('/audit/logs', { params: { page: 1, limit: FEED_HISTORY * 3 } })
      .then((res) => {
        const rows: FeedRow[] = (res.data.logs || []).filter((r: FeedRow) => FEED_EVENT_TYPES.includes(r.event_type));
        const history = rows.slice(0, FEED_HISTORY).map((r, i) => ({
          id: `h${i}`,
          at: r.timestamp ?? r.effective_at ?? '',
          message: feedMessage({ ...r, destination_stop_id: r.destination_stop_id ?? r.declared_destination_stop_id ?? null }),
        }));
        // Live rows that arrived while this was loading stay on top.
        setTicker((live) => [...live, ...history].slice(0, 50));
        setHistoryLoaded(true);
      })
      .catch(() => setHistoryLoaded(false));

    // 2. Listen for real-time updates, and say honestly whether they are arriving.
    const socket = io(API_BASE || undefined, { auth: { token: tokenStore.get() } });

    socket.on('connect', () => setLink('live'));
    socket.on('disconnect', (reason) => {
      // The client only stops trying when we closed it ourselves or the server sent us away.
      setLink(reason === 'io server disconnect' ? 'offline' : 'reconnecting');
    });
    socket.on('connect_error', () => {
      // `active` is false when the server refused us (for example an expired sign-in) and no retry will follow.
      setLink(socket.active ? 'reconnecting' : 'offline');
    });

    socket.on('fleet_update', (update: FleetStatus) => {
      setFleet((prev) => ({ ...prev, [update.vehicle_id]: update }));
    });

    socket.on('dispatch_updated', () => {
      // Re-fetch the fleet status when assignments change
      loadFleet();
    });

    socket.on('new_event', (event: FeedRow) => {
      tickerSeq.current += 1;
      const item = { id: `l${tickerSeq.current}`, message: feedMessage(event), at: event.effective_at ?? new Date().toISOString() };
      setTicker((prev) => [item, ...prev].slice(0, 50));
    });

    return () => {
      socket.disconnect();
    };
  }, [loadFleet]);

  const vehicles = sortForBoard(Object.values(fleet), now);
  const sum = totals(vehicles, now);
  const selectedBus = selectedId ? fleet[selectedId] ?? null : null;
  const anyPosition = vehicles.some((b) => b.current_lat && b.current_lon);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: 16, height: '100%', overflowY: 'auto' }}>
      <header style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'baseline', gap: 16, padding: '4px 0' }}>
        <h2 style={{ fontSize: 20, fontWeight: 600 }}>Fleet</h2>
        <div role="status" style={{ fontSize: 13, color: LINK_COLOR[link] }}>
          {LINK_TEXT[link]}
        </div>
      </header>

      <LoadError message={loadError} onRetry={loadFleet} />

      <dl aria-label="Today" className="glass-panel fleet-figures">
        {/* Until one read has succeeded there is nothing to add up: a dash, not a zero that looks like a fact. */}
        {(loaded
          ? [
              { label: 'Running', value: `${sum.running}`, of: ` of ${sum.vehicles}` },
              { label: 'Aboard', value: `${sum.aboard}`, of: sum.seats ? ` of ${sum.seats} seats` : '' },
              { label: 'Paid fares today', value: pesoAmount(sum.revenueCentavos), of: '' },
              { label: 'Need attention', value: `${sum.needAttention}`, of: '', alert: sum.needAttention > 0 },
            ]
          : ['Running', 'Aboard', 'Paid fares today', 'Need attention'].map((label) => ({ label, value: '–', of: '', alert: false }))
        ).map((f) => (
          <div key={f.label}>
            <dt style={figureLabel}>{f.label}</dt>
            <dd className="num" style={{ ...figureValue, color: f.alert ? 'var(--warning)' : 'var(--text-primary)' }}>
              {f.value}
              <span style={{ fontSize: 14, fontWeight: 400, color: 'var(--text-secondary)' }}>{f.of}</span>
            </dd>
          </div>
        ))}
      </dl>

      {/* Two columns that always fill the page, whatever the fleet size: what is happening (vehicles, then the
          feed) on the left, where (the map) on the right. On a narrow screen they stack. */}
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 16, flex: 1, minHeight: 0 }}>
        <div style={{ flex: '3 1 480px', minWidth: 0, display: 'flex', flexDirection: 'column', gap: 16 }}>
          <section aria-labelledby="vehicles-heading" className="glass-panel fleet-list" style={{ flexShrink: 0, display: 'flex', flexDirection: 'column' }}>
            <h3 id="vehicles-heading" style={{ fontSize: 14, fontWeight: 600, padding: '12px 16px', borderBottom: '1px solid var(--border)' }}>
              Vehicles
            </h3>
            {vehicles.length > 0 && (
              <ul style={{ listStyle: 'none' }}>
                {vehicles.map((bus) => {
                  const status = statusText(bus, now);
                  const a = attention(bus, now);
                  const statusColor = a === 'full' ? 'var(--danger)' : a === 'stale' ? 'var(--warning)' : 'var(--text-secondary)';
                  const parked = bus.status !== 'Active';
                  const gps = fixAge(bus.gps_fix_at, now);
                  return (
                    <li key={bus.vehicle_id} style={{ borderBottom: '1px solid var(--border)' }}>
                      <button
                        type="button"
                        onClick={() => setSelectedId(bus.vehicle_id)}
                        aria-label={`${bus.vehicle_id}. Show details`}
                        className={`fleet-row${parked ? ' parked' : ''}`}
                      >
                        <span className="mono id" style={{ fontWeight: 600 }} title={bus.vehicle_id}>{bus.vehicle_id}</span>
                        <span className="route" style={{ minWidth: 0 }}>
                          {bus.current_route || bus.assigned_route_name || 'No route'}
                          <span style={{ color: 'var(--text-secondary)' }}>
                            {' · '}
                            {bus.current_conductor_name || bus.assigned_conductor_name || 'No conductor'}
                          </span>
                        </span>
                        <span className="num end">
                          {bus.occupancy_now} / {bus.max_capacity}
                        </span>
                        <span className="num end">{pesoAmount(bus.daily_revenue || 0)}</span>
                        <span className="num quiet age">
                          synced {lastUsedText(bus.last_updated, now).toLowerCase()}
                          {gps ? ` · GPS ${gps}` : ''}
                        </span>
                        <span className="state" style={{ fontSize: 13, color: statusColor }}>{status}</span>
                      </button>
                    </li>
                  );
                })}
              </ul>
            )}
            {loaded && vehicles.length === 0 && (
              <p style={{ padding: '24px 16px', color: 'var(--text-secondary)' }}>
                No vehicles yet. Add one in Fleet Manager; it appears here once its conductor's phone syncs.
              </p>
            )}
            {!loaded && !loadError && <p style={{ padding: '24px 16px', color: 'var(--text-secondary)' }}>Loading…</p>}
          </section>
          <section aria-labelledby="feed-heading" className="glass-panel" style={{ flex: 1, minHeight: 200, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}>
            <h3 id="feed-heading" style={{ fontSize: 14, fontWeight: 600, padding: '12px 16px', borderBottom: '1px solid var(--border)' }}>
              Live feed
            </h3>
            <div style={{ flex: 1, overflowY: 'auto' }}>
              {ticker.length === 0 ? (
                <p style={{ padding: '16px', color: 'var(--text-secondary)', fontSize: 13 }}>
                  {historyLoaded === null
                    ? 'Loading recent activity…'
                    : historyLoaded
                      ? 'No boardings, payments or returns recorded yet. They appear here as phones upload them.'
                      : 'Could not load recent activity. New boardings, payments and returns still appear here as phones upload them.'}
                </p>
              ) : (
                <ol style={{ listStyle: 'none' }} aria-live="polite">
                  {ticker.map((item) => (
                    <li key={item.id} style={{ padding: '10px 16px', borderBottom: '1px solid var(--border)', display: 'flex', gap: 12 }}>
                      <span className="num" style={{ fontSize: 12, color: 'var(--text-secondary)', flex: '0 0 76px' }}>{feedTime(item.at, now)}</span>
                      <span style={{ fontSize: 13 }}>{item.message}</span>
                    </li>
                  ))}
                </ol>
              )}
            </div>
          </section>
        </div>

        <section aria-label="Map of running vehicles" className="glass-panel" style={{ flex: '2 1 320px', minWidth: 0, minHeight: 320, overflow: 'hidden', position: 'relative', padding: 0 }}>
          <div ref={mapContainerRef} style={{ width: '100%', height: '100%' }} />
          {!anyPosition && (
            <div style={{ position: 'absolute', inset: 'auto 0 12px 0', textAlign: 'center', fontSize: 13, color: 'var(--text-secondary)', pointerEvents: 'none' }}>
              No vehicle has sent a position yet
            </div>
          )}
        </section>
      </div>

      {selectedBus && (
        <Modal title={selectedBus.vehicle_id} onClose={() => setSelectedId(null)} width={520}>
          <dl style={{ display: 'grid', gridTemplateColumns: 'max-content 1fr', alignItems: 'baseline', columnGap: 24, rowGap: 8, fontSize: 14 }}>
            <dt style={figureLabel}>Status</dt>
            <dd>{statusText(selectedBus, now) || selectedBus.status || 'Unknown'}</dd>
            <dt style={figureLabel}>Route</dt>
            <dd>{selectedBus.current_route || selectedBus.assigned_route_name || 'No route'}</dd>
            <dt style={figureLabel}>Conductor</dt>
            <dd>{selectedBus.current_conductor_name || selectedBus.assigned_conductor_name || 'No conductor'}</dd>
            <dt style={figureLabel}>Aboard</dt>
            <dd className="num">
              {selectedBus.occupancy_now} of {selectedBus.max_capacity}
            </dd>
            <dt style={figureLabel}>Paid fares today</dt>
            <dd className="num">{pesoAmount(selectedBus.daily_revenue || 0)}</dd>
            <dt style={figureLabel}>Last upload</dt>
            <dd className="num">
              {selectedBus.last_updated
                ? `${new Date(selectedBus.last_updated).toLocaleTimeString()} (${lastUsedText(selectedBus.last_updated, now)})`
                : 'Never'}
            </dd>
            <dt style={figureLabel}>GPS</dt>
            <dd className="num">
              {fixAge(selectedBus.gps_fix_at, now)
                ? `Fix ${fixAge(selectedBus.gps_fix_at, now)}${selectedBus.gps_accuracy_m != null ? `, within ${Math.round(selectedBus.gps_accuracy_m)} m` : ''}`
                : 'No fix'}
            </dd>
          </dl>
          <p style={{ marginTop: 16, fontSize: 13, color: 'var(--text-secondary)' }}>
            Seats are not recorded one by one. The conductor's phone counts passengers per trip, so this is the number aboard,
            not who sits where.
          </p>
        </Modal>
      )}
    </div>
  );
}
