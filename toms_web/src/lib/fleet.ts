/** One vehicle as GET /api/fleet/status and the `fleet_update` socket event describe it. */
export interface FleetStatus {
  vehicle_id: string;
  plate_number?: string;
  current_route?: string;
  occupancy_now: number;
  max_capacity: number;
  /** Always null today: the server has no seat records (the app counts passengers, not seats). */
  seat_map: string | null;
  /** When the vehicle's phone last uploaded anything. */
  last_updated: string | null;
  /** Today's paid fares, in centavos. */
  daily_revenue: number;
  current_lat?: number | null;
  current_lon?: number | null;
  gps_fix_at?: string | null;
  gps_accuracy_m?: number | null;
  current_conductor_name?: string;
  assigned_route_name?: string;
  assigned_conductor_name?: string;
  status?: string;
}

/** How the dashboard's live link to the server is doing, as the socket reports it. Never assumed. */
export type LinkState = 'connecting' | 'live' | 'reconnecting' | 'offline';

export const LINK_TEXT: Record<LinkState, string> = {
  connecting: 'Connecting…',
  live: 'Live',
  reconnecting: 'Reconnecting…',
  offline: 'Not live: updates stopped',
};

/** No upload for this long and the vehicle's figures are called stale. */
export const STALE_AFTER_MINUTES = 10;

export type Attention = 'full' | 'stale' | 'none';

/** Whether a running vehicle needs someone to look. A vehicle that is not Active is not a problem; it is parked. */
export function attention(bus: FleetStatus, now = Date.now()): Attention {
  if (bus.status !== 'Active') return 'none';
  if (bus.max_capacity > 0 && bus.occupancy_now >= bus.max_capacity) return 'full';
  const t = bus.last_updated ? new Date(bus.last_updated).getTime() : NaN;
  if (Number.isNaN(t) || now - t > STALE_AFTER_MINUTES * 60_000) return 'stale';
  return 'none';
}

/** Vehicles that need someone first, then running ones, then parked ones; by ID within each group. */
export function sortForBoard(fleet: FleetStatus[], now = Date.now()): FleetStatus[] {
  const rank = (b: FleetStatus) => (attention(b, now) !== 'none' ? 0 : b.status === 'Active' ? 1 : 2);
  return [...fleet].sort((a, b) => rank(a) - rank(b) || a.vehicle_id.localeCompare(b.vehicle_id));
}

/** The figures at the top of the board. Revenue stays in centavos until it is shown. */
export function totals(fleet: FleetStatus[], now = Date.now()) {
  const active = fleet.filter((b) => b.status === 'Active');
  return {
    running: active.length,
    vehicles: fleet.length,
    aboard: fleet.reduce((n, b) => n + (b.occupancy_now || 0), 0),
    capacity: active.reduce((n, b) => n + (b.max_capacity || 0), 0),
    revenueCentavos: fleet.reduce((n, b) => n + (b.daily_revenue || 0), 0),
    needAttention: fleet.filter((b) => attention(b, now) !== 'none').length,
  };
}

/** Pesos with centavos and thousands separators, in tabular figures by the caller. */
export function pesoAmount(centavos: number): string {
  return `₱${(centavos / 100).toLocaleString('en-PH', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}

/** The event types the Live feed shows: boardings and card changes (paid, returned, lost). */
export const FEED_EVENT_TYPES = ['trip_created', 'card_state_changed'];

/** A feed time: the clock time today, otherwise the short date. Empty when the time is unknown. */
export function feedTime(iso: string, now = Date.now()): string {
  const t = new Date(iso);
  if (!iso || Number.isNaN(t.getTime())) return '';
  const today = new Date(now);
  const sameDay = t.getFullYear() === today.getFullYear() && t.getMonth() === today.getMonth() && t.getDate() === today.getDate();
  return sameDay
    ? t.toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })
    : t.toLocaleDateString([], { month: 'short', day: 'numeric' });
}

/** What the status column says, in words. Empty when there is nothing to say. */
export function statusText(bus: FleetStatus, now = Date.now()): string {
  if (bus.status === 'Offline') return 'Offline';
  if (bus.status === 'Maintenance') return 'In maintenance';
  const a = attention(bus, now);
  if (a === 'full') return 'Full';
  if (a === 'stale') return bus.last_updated ? 'No recent upload' : 'Never uploaded';
  return '';
}
