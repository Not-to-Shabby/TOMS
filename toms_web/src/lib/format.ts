/** Centavos to a peso string. Null stays a dash so "no fare" is not shown as P0.00. */
export function pesos(centavos: number | null | undefined, zero = '-'): string {
  if (centavos === null || centavos === undefined) return '-';
  if (centavos === 0) return zero;
  return `₱${(centavos / 100).toFixed(2)}`;
}

export function stopRange(boarding?: string | null, declared?: string | null, actual?: string | null): string {
  if (!boarding && !declared) return '-';
  const dest = actual && actual !== declared ? `${actual} (declared ${declared ?? '?'})` : (declared ?? '?');
  return `${boarding ?? '?'} ➔ ${dest}`;
}

interface TripStops {
  boarding_stop_id: string | null;
  declared_destination_stop_id: string | null;
  actual_destination_stop_id: string | null;
  boarding_stop_name?: string | null;
  declared_destination_stop_name?: string | null;
  actual_destination_stop_name?: string | null;
}

/** From where to where, by name. An id nobody has a name for (a stop replaced before names were kept) is shown as it is. */
export const tripStops = (t: TripStops): string =>
  stopRange(
    t.boarding_stop_name ?? t.boarding_stop_id,
    t.declared_destination_stop_name ?? t.declared_destination_stop_id,
    t.actual_destination_stop_name ?? t.actual_destination_stop_id,
  );

export function shortId(id: string | null | undefined, length = 8): string {
  return id ? id.slice(0, length) : '-';
}

const EVENT_LABELS: Record<string, string> = {
  trip_created: 'Boarded',
  shift_started: 'Shift started',
  shift_ended: 'Shift ended',
  fare_recovered: 'Paid late',
  fare_written_off: 'Fare written off',
  conductor_released_unpaid: 'Card released unpaid',
  rm_stored_read: 'Return Machine: stored card read',
  rm_unverified: 'Return Machine: payment not checked',
  rm_lost_gap: 'Return Machine: card reads lost',
  rm_late_replies: 'Return Machine: late replies',
};

const CARD_STATE_LABELS: Record<string, string> = {
  AVAILABLE: 'Card free again',
  ASSIGNED_UNPAID: 'Not paid yet',
  ASSIGNED_PAID: 'Paid',
  RETURNED: 'Returned',
  RETURNED_UNPAID: 'Returned unpaid',
  LOST: 'Card lost',
};

const CHANNEL_LABELS: Record<string, string> = {
  data_a: 'Main data connection',
  data_b: 'Second data connection',
  sms: 'SMS',
  late_sync: 'Late sync',
};

/** An unknown code is still shown, as readable words, so a newer phone's events are never hidden. */
const words = (code: string) => {
  const s = code.replace(/_/g, ' ').toLowerCase();
  return s.charAt(0).toUpperCase() + s.slice(1);
};

/** An event in plain words. A card change is named after what the card became. */
export function eventLabel(type: string, cardState?: string | null): string {
  if (type === 'card_state_changed') return cardState ? CARD_STATE_LABELS[cardState] ?? words(cardState) : 'Card changed';
  return EVENT_LABELS[type] ?? words(type);
}

export const channelLabel = (channel: string): string => CHANNEL_LABELS[channel] ?? words(channel);

/** 7 is "07:00–08:00". */
export function hourText(hour: number): string {
  const h = (n: number) => `${String(n % 24).padStart(2, '0')}:00`;
  return `${h(hour)}–${h(hour + 1)}`;
}

/** "45 min", "1 h 05 min". */
export function minutesText(minutes: number): string {
  if (minutes < 60) return `${minutes} min`;
  return `${Math.floor(minutes / 60)} h ${String(minutes % 60).padStart(2, '0')} min`;
}

/** "3 min ago" style age for a GPS fix. Returns null when there is no fix. */
export function fixAge(fixAt: string | null | undefined, now = Date.now()): string | null {
  if (!fixAt) return null;
  const seconds = Math.max(0, Math.round((now - new Date(fixAt).getTime()) / 1000));
  if (seconds < 90) return `${seconds}s ago`;
  const minutes = Math.round(seconds / 60);
  if (minutes < 90) return `${minutes} min ago`;
  return `${Math.round(minutes / 60)} h ago`;
}

export interface CategoryShare {
  category: string;
  revenue: number;
  percent: number;
}

/** Sums revenue per passenger category across days, largest first. Percent is of the grand total. */
export function categoryShares(days: { by_category: Record<string, number> }[]): CategoryShare[] {
  const totals = new Map<string, number>();
  for (const day of days) {
    for (const [category, revenue] of Object.entries(day.by_category)) {
      totals.set(category, (totals.get(category) ?? 0) + revenue);
    }
  }
  const grand = [...totals.values()].reduce((a, b) => a + b, 0);
  return [...totals.entries()]
    .map(([category, revenue]) => ({ category, revenue, percent: grand > 0 ? (revenue / grand) * 100 : 0 }))
    .sort((a, b) => b.revenue - a.revenue || a.category.localeCompare(b.category));
}

export function categoryLabel(category: string): string {
  return category === 'regular' ? 'Regular fare' : category.charAt(0).toUpperCase() + category.slice(1);
}

interface PartyLine {
  categoryId: string | null;
  count: number;
}

/** "2 regular, 1 student" for a group. An old trip with no lines is "1 regular" (or the count it had). */
export function partyText(lines: PartyLine[] | null | undefined, count: number): string {
  if (!lines || lines.length === 0) return count === 1 ? '1 passenger' : `${count} passengers`;
  return lines.map((l) => `${l.count} ${(l.categoryId ?? 'regular').toLowerCase()}`).join(', ');
}

/** People per paid-or-unpaid trip over the period. 0 when there were no trips. */
export function averagePartySize(days: { total_boardings: number; total_trips: number }[]): number {
  const trips = days.reduce((n, d) => n + d.total_trips, 0);
  return trips > 0 ? days.reduce((n, d) => n + d.total_boardings, 0) / trips : 0;
}

/** Percent of trips that have been paid. Trips, not people: one card is paid once for the whole group. */
export function paidShare(days: { total_payments: number; total_trips: number }[]): number {
  const trips = days.reduce((n, d) => n + d.total_trips, 0);
  return trips > 0 ? (days.reduce((n, d) => n + d.total_payments, 0) / trips) * 100 : 0;
}

export interface FeedEvent {
  event_type: string;
  vehicle_id: string | null;
  card_state: string | null;
  passenger_count: number | null;
  fare_centavos: number | null;
  destination_stop_id: string | null;
  /** The stop's name, when the server has one for the id. */
  destination_stop_name?: string | null;
}

/** One readable line for the Live Feed, in words only (no emoji). Unknown event types still produce a line, so nothing is silently dropped. */
export function feedMessage(e: FeedEvent): string {
  const bus = e.vehicle_id ?? 'Unassigned phone';
  const people = e.passenger_count && e.passenger_count > 1 ? `${e.passenger_count} passengers` : '1 passenger';
  const fare = e.fare_centavos ? ` ${pesos(e.fare_centavos)}` : '';
  const destination = e.destination_stop_name ?? e.destination_stop_id;
  if (e.event_type === 'trip_created') {
    return `${bus}: ${people} boarded${destination ? ` for ${destination}` : ''}${fare ? ` (${fare.trim()})` : ''}`;
  }
  if (e.event_type === 'card_state_changed') {
    switch (e.card_state) {
      case 'ASSIGNED_PAID': return `${bus}: paid${fare} for ${people}`;
      case 'RETURNED': return `${bus}: card returned, ${people} off`;
      case 'RETURNED_UNPAID': return `${bus}: card returned UNPAID${fare}`;
      case 'AVAILABLE': return `${bus}: card free again`;
      case 'LOST': return `${bus}: card marked lost`;
      default: return `${bus}: card ${(e.card_state ?? 'changed').toLowerCase().replace(/_/g, ' ')}`;
    }
  }
  return `${bus}: ${e.event_type.replace(/_/g, ' ')}`;
}

/** A blank box means the standard 20%. A typed 0 means no discount and must stay 0. */
export function discountOrDefault(value: string): number {
  if (value.trim() === '') return 20;
  const n = Number(value);
  return Number.isFinite(n) ? n : 20;
}

/** Today in the browser's own time zone. toISOString() is UTC and gives yesterday in the early morning in Manila. */
export function localToday(now = new Date()): string {
  const m = String(now.getMonth() + 1).padStart(2, '0');
  const d = String(now.getDate()).padStart(2, '0');
  return `${now.getFullYear()}-${m}-${d}`;
}

/** "Never", "just now", "3 h ago", "yesterday", "5 days ago", or the date once it is more than a month old. */
export function lastUsedText(iso: string | null | undefined, now = Date.now()): string {
  if (!iso) return 'Never';
  const then = new Date(iso).getTime();
  if (Number.isNaN(then)) return 'Never';
  const minutes = Math.max(0, Math.round((now - then) / 60000));
  if (minutes < 2) return 'just now';
  if (minutes < 90) return `${minutes} min ago`;
  const hours = Math.round(minutes / 60);
  if (hours < 24) return `${hours} h ago`;
  const days = Math.floor(hours / 24);
  if (days === 1) return 'yesterday';
  if (days < 31) return `${days} days ago`;
  return new Date(iso).toLocaleDateString();
}

/** The state of a trip in words an admin recognises. */
export function tripStateText(state: string, paid: boolean): string {
  if (state === 'ASSIGNED_UNPAID') return 'Aboard, not paid';
  if (state === 'ASSIGNED_PAID') return 'Aboard, paid';
  if (state === 'RETURNED') return 'Returned';
  if (state === 'RETURNED_UNPAID') return 'Returned unpaid';
  if (state === 'LOST') return 'Card lost';
  return paid ? 'Paid' : state.toLowerCase().replace(/_/g, ' ');
}
