import { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { api, downloadFile } from '../lib/api';
import { loadErrorMessage } from '../lib/loadError';
import { eventLabel, pesos } from '../lib/format';
import LoadError from './LoadError';

type Group = 'still_unpaid' | 'written_off' | 'paid_late' | 'unaccounted';
type Flag = 'amount_mismatch' | 'payment_and_write_off' | 'payment_without_unpaid_return' | 'written_off_but_paid';

interface UncollectedTrip {
  id: string;
  trip_id: string;
  /** null: in none of the four figures, listed only because its records need a look. */
  group: Group | null;
  flags: Flag[];
  fare_cents: number;
  event_cents: number[];
  boarded_at: string;
  settled_at: string | null;
  shift_id: string | null;
  shift_started_at: string | null;
  shift_ended_at: string | null;
  conductor: string | null;
  vehicle_id: string | null;
  nfc_uid: string;
  card_state: string;
}

/** GET /api/analytics/uncollected. A trip is in one group only; see toms_backend/src/uncollected.ts for the order. */
interface Uncollected {
  groups: Record<Group, { trips: number; cents: number }>;
  left_out: { trips: number; cents: number };
  conductors: string[];
  trips: UncollectedTrip[];
}

const GROUPS: { id: Group; label: string; meaning: string }[] = [
  { id: 'still_unpaid', label: 'Still unpaid', meaning: 'The shift has ended and no payment or write-off was recorded.' },
  { id: 'written_off', label: 'Written off', meaning: 'Recorded as uncollected at the end of a shift. This is final.' },
  { id: 'paid_late', label: 'Paid late', meaning: 'Paid after the card came back unpaid. This money is in the revenue.' },
  { id: 'unaccounted', label: 'Unaccounted', meaning: 'No payment and no write-off, and the card is no longer out. Often a lost card.' },
];

const FLAG_TEXT: Record<Flag, string> = {
  amount_mismatch: 'A later record has another amount. The fare of the trip is used',
  payment_and_write_off: 'A late payment and a write-off are both recorded. The payment is not counted',
  payment_without_unpaid_return: 'A late payment is recorded, but the card never came back unpaid. It is not counted',
  written_off_but_paid: 'Written off although the fare was marked paid. The fare counts as collected',
};

const ROWS_SHOWN = 20;
const quiet = { color: 'var(--text-secondary)', fontSize: 13 } as const;
const cell = { padding: '8px 12px 8px 0', textAlign: 'left', verticalAlign: 'top' } as const;
const selectStyle = { padding: '8px 12px', maxWidth: 200, borderRadius: 'var(--radius)', background: 'var(--bg-dark)', color: 'var(--text-primary)', border: '1px solid var(--border)' } as const;

const tripCount = (n: number) => `${n} ${n === 1 ? 'trip' : 'trips'}`;
const when = (iso: string) => new Date(iso).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });

export default function UncollectedSection({ days }: { days: number }) {
  const [vehicleId, setVehicleId] = useState('');
  const [conductor, setConductor] = useState('');
  const [vehicles, setVehicles] = useState<string[]>([]);
  const [chosen, setChosen] = useState<Group | null>(null);
  const [attempt, setAttempt] = useState(0);
  const [exportFailed, setExportFailed] = useState(false);
  const query = new URLSearchParams({ days: String(days), ...(vehicleId && { vehicle_id: vehicleId }), ...(conductor && { conductor }) }).toString();
  const wanted = `${query}#${attempt}`;
  // Kept with the request it answers, so an old answer is never shown under new filters.
  const [answer, setAnswer] = useState<{ for: string; data?: Uncollected; error?: string }>({ for: '' });

  useEffect(() => {
    api
      .get('/vehicles')
      .then((res) => setVehicles(res.data.map((v: { id: string }) => v.id)))
      .catch((err) => console.error('Failed to load vehicles', err));
  }, []);

  useEffect(() => {
    let current = true;
    api
      .get(`/analytics/uncollected?${query}`)
      .then((res) => current && setAnswer({ for: wanted, data: res.data }))
      .catch((err) => current && setAnswer({ for: wanted, error: loadErrorMessage(err, 'the uncollected fares') }));
    return () => {
      current = false;
    };
  }, [query, wanted]);

  const loading = answer.for !== wanted;
  const data = loading ? undefined : answer.data;
  // The last known names stay in the list while a new answer loads, and the chosen one always does.
  const conductors = [...new Set([...(answer.data?.conductors ?? []), ...(conductor ? [conductor] : [])])];
  const toCheck = data?.trips.filter((t) => t.group === null) ?? [];
  const filled = data ? GROUPS.filter((g) => data.groups[g.id].trips > 0) : [];
  // The group asked for, or the first one with trips, the most pressing being first.
  const open = filled.find((g) => g.id === chosen) ?? [...filled].sort((a, b) => Number(b.id === 'unaccounted') - Number(a.id === 'unaccounted'))[0];
  const nothing = data !== undefined && data.trips.length === 0;

  const exportCsv = () => {
    setExportFailed(false);
    downloadFile(`/export/uncollected?${query}`, 'toms_uncollected_fares.csv').catch(() => setExportFailed(true));
  };

  return (
    <section aria-labelledby="uncollected-heading" className="glass-panel" style={{ padding: 24, display: 'flex', flexDirection: 'column', gap: 16 }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, justifyContent: 'space-between', alignItems: 'center' }}>
        <div>
          <h3 id="uncollected-heading" style={{ fontSize: 18 }}>Not collected</h3>
          <div style={quiet}>Fares not paid when they were due, by the day the passenger boarded.</div>
        </div>
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, alignItems: 'center' }}>
          <label style={{ ...quiet, display: 'flex', alignItems: 'center', gap: 8 }}>
            Vehicle
            <select value={vehicleId} onChange={(e) => setVehicleId(e.target.value)} style={selectStyle}>
              <option value="">All vehicles</option>
              {vehicles.map((id) => <option key={id} value={id}>{id}</option>)}
            </select>
          </label>
          <label style={{ ...quiet, display: 'flex', alignItems: 'center', gap: 8 }}>
            Conductor
            <select value={conductor} onChange={(e) => setConductor(e.target.value)} style={selectStyle}>
              <option value="">All conductors</option>
              {conductors.map((name) => <option key={name} value={name}>{name}</option>)}
            </select>
          </label>
          <button
            type="button"
            onClick={exportCsv}
            disabled={!data || nothing}
            style={{ padding: '8px 16px', borderRadius: 'var(--radius)', background: 'transparent', border: '1px solid var(--border-strong)', color: !data || nothing ? 'var(--text-disabled)' : 'var(--text-primary)', cursor: !data || nothing ? 'not-allowed' : 'pointer', fontWeight: 600, fontSize: 14 }}
          >
            Export uncollected CSV
          </button>
        </div>
      </div>
      {exportFailed && <div role="alert" style={{ color: 'var(--danger)', fontSize: 13 }}>Export failed. Please try again.</div>}

      <LoadError message={loading ? null : answer.error ?? null} onRetry={() => setAttempt((n) => n + 1)} />
      {loading && <p style={quiet}>Loading…</p>}
      {data && filled.length === 0 && <p style={{ color: 'var(--text-secondary)' }}>No uncollected fares in this period</p>}
      {data && open && (
        <>
          <div role="group" aria-label="Uncollected fares by group" className="uncollected-figures">
            {GROUPS.map((g) => {
              const { trips, cents } = data.groups[g.id];
              return (
                <button key={g.id} type="button" disabled={trips === 0} aria-pressed={g.id === open.id} onClick={() => setChosen(g.id)}>
                  <span style={quiet}>{g.label}</span>
                  <span className="num" style={{ fontSize: 24, fontWeight: 600, color: g.id === 'unaccounted' && trips > 0 ? 'var(--danger)' : undefined }}>
                    {pesos(cents, '₱0.00')}
                  </span>
                  <span className="num" style={quiet}>{tripCount(trips)}</span>
                </button>
              );
            })}
          </div>
          <div>
            <h4 style={{ fontSize: 16, fontWeight: 600 }}>{open.label}</h4>
            <p style={{ ...quiet, margin: '4px 0 8px' }}>{open.meaning}</p>
            <TripTable key={`${wanted}${open.id}`} trips={data.trips.filter((t) => t.group === open.id)} settled={open.id === 'written_off' ? 'Written off' : open.id === 'paid_late' ? 'Paid' : null} />
          </div>
        </>
      )}
      {toCheck.length > 0 && (
        <div>
          <h4 style={{ fontSize: 16, fontWeight: 600 }}>Records to check</h4>
          <p style={{ ...quiet, margin: '4px 0 8px' }}>In none of the four figures, but their records do not fit together.</p>
          <TripTable key={wanted} trips={toCheck} settled={null} />
        </div>
      )}
      {data && data.left_out.trips > 0 && (
        <p style={quiet}>
          Not included: {tripCount(data.left_out.trips)} still unpaid ({pesos(data.left_out.cents, '₱0.00')}) whose shift has not ended, or whose end has not
          reached the server.
        </p>
      )}
    </section>
  );
}

function TripTable({ trips, settled }: { trips: UncollectedTrip[]; settled: string | null }) {
  const [all, setAll] = useState(false);
  return (
    <>
      <table style={{ width: '100%', borderCollapse: 'collapse', fontSize: 13 }}>
        <thead>
          <tr style={quiet}>
            <th style={cell}>Boarded</th>
            <th style={{ ...cell, paddingRight: 24, textAlign: 'right' }}>Fare</th>
            {settled && <th style={cell}>{settled}</th>}
            <th style={cell}>Conductor</th>
            <th style={cell}>Shift</th>
            <th style={cell}>Vehicle</th>
            <th style={cell}>Card</th>
            <th style={cell} aria-label="Audit log" />
          </tr>
        </thead>
        <tbody>
          {(all ? trips : trips.slice(0, ROWS_SHOWN)).map((t) => (
            <tr key={t.id} style={{ borderTop: '1px solid var(--border)' }}>
              <td className="num" style={{ ...cell, whiteSpace: 'nowrap' }}>{when(t.boarded_at)}</td>
              <td className="num" style={{ ...cell, paddingRight: 24, textAlign: 'right', fontWeight: 600 }}>
                {pesos(t.fare_cents, '₱0.00')}
              </td>
              {settled && <td className="num" style={{ ...cell, whiteSpace: 'nowrap' }}>{t.settled_at ? when(t.settled_at) : '-'}</td>}
              <td style={cell}>{t.conductor ?? 'Unknown'}</td>
              <td className="num" style={cell}>
                {t.shift_started_at ? `From ${when(t.shift_started_at)}` : 'Unknown'}
                {t.shift_started_at && !t.shift_ended_at ? ', still open' : ''}
              </td>
              <td style={cell}>{t.vehicle_id ?? 'Unassigned'}</td>
              <td style={cell}>
                <span className="mono">{t.nfc_uid}</span>
                <div style={quiet}>{eventLabel('card_state_changed', t.card_state)}</div>
              </td>
              <td style={cell}>
                <Link to={`/audit?search=${t.trip_id}`} style={{ color: 'var(--accent)' }}>Audit log</Link>
                {t.flags.map((f) => (
                  <div key={f} style={{ color: 'var(--warning)', whiteSpace: 'normal', minWidth: 200 }}>
                    {FLAG_TEXT[f]}
                    {f === 'amount_mismatch' ? ` (recorded: ${t.event_cents.map((c) => pesos(c, '₱0.00')).join(', ')})` : ''}.
                  </div>
                ))}
              </td>
            </tr>
          ))}
        </tbody>
      </table>
      {trips.length > ROWS_SHOWN && (
        <button type="button" onClick={() => setAll(!all)} style={{ marginTop: 8, background: 'none', border: 'none', color: 'var(--accent)', textDecoration: 'underline', cursor: 'pointer', fontSize: 13, padding: '6px 0' }}>
          {all ? 'Show fewer trips' : `Show all ${trips.length} trips`}
        </button>
      )}
    </>
  );
}
