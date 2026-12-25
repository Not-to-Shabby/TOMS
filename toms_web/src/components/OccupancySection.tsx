import { useEffect, useState } from 'react';
import { api, downloadFile } from '../lib/api';
import { loadErrorMessage } from '../lib/loadError';
import { hourText, minutesText } from '../lib/format';
import LoadError from './LoadError';

/** GET /api/analytics/occupancy. "Aboard" is what it is on the Fleet page: passengers whose card is still out. */
interface Occupancy {
  timezone: string;
  days_with_trips: number;
  trips: number;
  cut_off_trips: number;
  cut_off_passengers: number;
  /** null: that hour has not happened yet on any day of the period. */
  hours: { hour: number; average: number | null; highest: number | null }[];
  stops: { stop: string; boardings: number; alightings: number }[];
  full_bus: { date: string; minutes: number }[];
}

const STOPS_SHOWN = 10;
const quiet = { color: 'var(--text-secondary)', fontSize: 13 } as const;
const heading = { fontSize: 16, fontWeight: 600 } as const;
const cell = { padding: '6px 12px 6px 0', textAlign: 'left' } as const;
const numberCell = { ...cell, textAlign: 'right' } as const;

const plural = (n: number, one: string) => `${n} ${one}${n === 1 ? '' : 's'}`;
/** The date as the server sent it (a local day), without shifting it to the browser's time zone. */
const dayText = (date: string) => new Date(`${date}T00:00:00`).toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric' });

export default function OccupancySection({ days }: { days: number }) {
  const [vehicleId, setVehicleId] = useState('');
  const [vehicles, setVehicles] = useState<string[]>([]);
  const [attempt, setAttempt] = useState(0);
  const [exportFailed, setExportFailed] = useState(false);
  const query = `days=${days}${vehicleId ? `&vehicle_id=${encodeURIComponent(vehicleId)}` : ''}`;
  const wanted = `${query}#${attempt}`;
  // Kept with the request it answers, so an old answer is never shown under new filters.
  const [answer, setAnswer] = useState<{ for: string; data?: Occupancy; error?: string }>({ for: '' });

  useEffect(() => {
    api
      .get('/vehicles')
      .then((res) => setVehicles(res.data.map((v: { id: string }) => v.id)))
      .catch((err) => console.error('Failed to load vehicles', err));
  }, []);

  useEffect(() => {
    let current = true;
    api
      .get(`/analytics/occupancy?${query}`)
      .then((res) => current && setAnswer({ for: wanted, data: res.data }))
      .catch((err) => current && setAnswer({ for: wanted, error: loadErrorMessage(err, 'the occupancy history') }));
    return () => {
      current = false;
    };
  }, [query, wanted]);

  const loading = answer.for !== wanted;
  const data = loading ? undefined : answer.data;
  const empty = data !== undefined && data.trips === 0 && data.days_with_trips === 0;

  const exportCsv = () => {
    setExportFailed(false);
    downloadFile(`/export/occupancy?${query}`, 'toms_hourly_occupancy.csv').catch(() => setExportFailed(true));
  };

  return (
    <section aria-labelledby="occupancy-heading" className="glass-panel" style={{ padding: 24, display: 'flex', flexDirection: 'column', gap: 24 }}>
      <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, justifyContent: 'space-between', alignItems: 'center' }}>
        <div>
          <h3 id="occupancy-heading" style={{ fontSize: 18 }}>Occupancy</h3>
          <div style={quiet}>Passengers aboard are those whose card is still out, as on the Fleet Dashboard.</div>
        </div>
        <div style={{ display: 'flex', flexWrap: 'wrap', gap: 12, alignItems: 'center' }}>
          <label style={{ ...quiet, display: 'flex', alignItems: 'center', gap: 8 }}>
            Vehicle
            <select
              value={vehicleId}
              onChange={(e) => setVehicleId(e.target.value)}
              style={{ padding: '8px 12px', maxWidth: 220, borderRadius: 'var(--radius)', background: 'var(--bg-dark)', color: 'var(--text-primary)', border: '1px solid var(--border)' }}
            >
              <option value="">All vehicles</option>
              {vehicles.map((id) => <option key={id} value={id}>{id}</option>)}
            </select>
          </label>
          <button
            type="button"
            onClick={exportCsv}
            disabled={!data || empty}
            style={{ padding: '8px 16px', borderRadius: 'var(--radius)', background: 'transparent', border: '1px solid var(--border-strong)', color: !data || empty ? 'var(--text-disabled)' : 'var(--text-primary)', cursor: !data || empty ? 'not-allowed' : 'pointer', fontWeight: 600, fontSize: 14 }}
          >
            Export hourly CSV
          </button>
        </div>
      </div>
      {exportFailed && <div role="alert" style={{ color: 'var(--danger)', fontSize: 13 }}>Export failed. Please try again.</div>}

      <LoadError message={loading ? null : answer.error ?? null} onRetry={() => setAttempt((n) => n + 1)} />
      {loading && <p style={quiet}>Loading…</p>}
      {empty && <p style={{ color: 'var(--text-secondary)' }}>No trips in this period</p>}
      {data && !empty && (
        <>
          {data.cut_off_trips > 0 && (
            <p style={{ fontSize: 13 }}>
              {plural(data.cut_off_trips, 'trip')} ({plural(data.cut_off_passengers, 'passenger')}) of {data.trips} had no return recorded and{' '}
              {data.cut_off_trips === 1 ? 'was' : 'were'} cut off at the end of the shift or day. The figures may count those passengers aboard for too long.
            </p>
          )}
          <HourChart data={data} />
          <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(min(320px, 100%), 1fr))', gap: 32, alignItems: 'start' }}>
            <StopTable stops={data.stops} />
            <FullBus days={data.full_bus} oneVehicle={vehicleId !== ''} />
          </div>
        </>
      )}
    </section>
  );
}

function HourChart({ data }: { data: Occupancy }) {
  const top = Math.max(...data.hours.map((h) => h.highest ?? 0), 1);
  const busiest = data.hours.reduce((a, b) => ((b.average ?? 0) - (a.average ?? 0) || (b.highest ?? 0) - (a.highest ?? 0)) > 0 ? b : a);
  const height = (n: number | null) => `${((n ?? 0) / top) * 100}%`;
  return (
    <div>
      <h4 style={heading}>Passengers aboard by hour of day</h4>
      <p style={{ ...quiet, margin: '4px 0 16px' }}>
        Busiest hour {hourText(busiest.hour)}: {busiest.average} aboard on average, {busiest.highest} at the highest. Average over{' '}
        {plural(data.days_with_trips, 'day')} with trips, {data.timezone} time.
      </p>
      <div style={{ ...quiet, display: 'flex', gap: 16, marginBottom: 8 }}>
        <Key color="var(--accent)" label="Average" />
        <Key color="var(--border-strong)" label="Highest" />
      </div>
      {/* The same figures are in the table below, so the drawing is hidden from screen readers. */}
      <div aria-hidden="true" className="hour-chart">
        {data.hours.map((h) => (
          <div key={h.hour} className="hour-bar" title={h.average === null ? `${hourText(h.hour)}: not reached yet` : `${hourText(h.hour)}: ${h.average} on average, ${h.highest} at the highest`}>
            <div className="hour-bar-area">
              <span style={{ height: height(h.highest), background: 'var(--border-strong)' }} />
              <span style={{ height: height(h.average), background: 'var(--accent)' }} />
            </div>
            <span className="num">{h.hour % 3 === 0 ? String(h.hour).padStart(2, '0') : ''}</span>
          </div>
        ))}
      </div>
      <details style={{ marginTop: 12 }}>
        <summary style={{ cursor: 'pointer', fontSize: 13 }}>Show the hours as a table</summary>
        <table style={{ borderCollapse: 'collapse', fontSize: 13, marginTop: 8 }}>
          <thead>
            <tr style={quiet}><th style={cell}>Hour</th><th style={numberCell}>Average</th><th style={numberCell}>Highest</th></tr>
          </thead>
          <tbody>
            {data.hours.filter((h) => h.highest).map((h) => (
              <tr key={h.hour} className="num" style={{ borderTop: '1px solid var(--border)' }}>
                <td style={cell}>{hourText(h.hour)}</td><td style={numberCell}>{h.average}</td><td style={numberCell}>{h.highest}</td>
              </tr>
            ))}
          </tbody>
        </table>
        <p style={{ ...quiet, marginTop: 8 }}>Hours not listed had nobody aboard, or have not come yet.</p>
      </details>
    </div>
  );
}

function Key({ color, label }: { color: string; label: string }) {
  return (
    <span style={{ display: 'inline-flex', alignItems: 'center', gap: 6 }}>
      <span aria-hidden="true" style={{ width: 10, height: 10, borderRadius: 2, background: color }} />
      {label}
    </span>
  );
}

/** A bar drawn beside its figure. The figure is the text, the bar only shows the size. */
function Bar({ share, color }: { share: number; color: string }) {
  return <div aria-hidden="true" style={{ height: 6, borderRadius: 3, width: `${share * 100}%`, minWidth: share > 0 ? 2 : 0, background: color }} />;
}

function StopTable({ stops }: { stops: Occupancy['stops'] }) {
  const [all, setAll] = useState(false);
  const top = Math.max(...stops.flatMap((s) => [s.boardings, s.alightings]), 1);
  const shown = all ? stops : stops.slice(0, STOPS_SHOWN);
  return (
    <div>
      <h4 style={heading}>Boardings and alightings by stop</h4>
      <p style={{ ...quiet, margin: '4px 0 12px' }}>In passengers. Getting off is counted at the trip's destination once the card is back.</p>
      {stops.length === 0 ? (
        <p style={quiet}>Nobody boarded or got off in this period.</p>
      ) : (
        <table className="bar-table">
          <thead>
            <tr style={quiet}><th style={cell}>Stop</th><th style={numberCell}>On</th><th style={numberCell}>Off</th><th aria-hidden="true" style={{ width: '35%' }} /></tr>
          </thead>
          <tbody>
            {shown.map((s) => (
              <tr key={s.stop} style={{ borderTop: '1px solid var(--border)' }}>
                <td style={{ ...cell, overflowWrap: 'anywhere' }}>{s.stop}</td>
                <td className="num" style={numberCell}>{s.boardings}</td>
                <td className="num" style={numberCell}>{s.alightings}</td>
                <td aria-hidden="true">
                  <div style={{ display: 'grid', gap: 3 }}>
                    <Bar share={s.boardings / top} color="var(--accent)" />
                    <Bar share={s.alightings / top} color="#737373" />
                  </div>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {stops.length > STOPS_SHOWN && (
        <button type="button" onClick={() => setAll(!all)} style={{ marginTop: 8, background: 'none', border: 'none', color: 'var(--accent)', textDecoration: 'underline', cursor: 'pointer', fontSize: 13, padding: '6px 0' }}>
          {all ? 'Show fewer stops' : `Show all ${stops.length} stops`}
        </button>
      )}
    </div>
  );
}

function FullBus({ days, oneVehicle }: { days: Occupancy['full_bus']; oneVehicle: boolean }) {
  const full = days.filter((d) => d.minutes > 0);
  const total = full.reduce((n, d) => n + d.minutes, 0);
  const top = Math.max(...full.map((d) => d.minutes), 1);
  return (
    <div>
      <h4 style={heading}>Time with a full bus</h4>
      <p style={{ ...quiet, margin: '4px 0 12px' }}>
        {full.length === 0
          ? `No vehicle reached its passenger capacity on the ${plural(days.length, 'day')} with trips.`
          : `${minutesText(total)} in total, on ${full.length} of ${plural(days.length, 'day')} with trips. Counted while aboard is at or above the present capacity${oneVehicle ? '' : ', added up over all vehicles'}.`}
      </p>
      {full.length > 0 && (
        <table className="bar-table">
          <thead>
            <tr style={quiet}><th style={cell}>Day</th><th style={numberCell}>Full for</th><th aria-hidden="true" style={{ width: '45%' }} /></tr>
          </thead>
          <tbody>
            {full.map((d) => (
              <tr key={d.date} style={{ borderTop: '1px solid var(--border)' }}>
                <td style={cell}>{dayText(d.date)}</td>
                <td className="num" style={numberCell}>{minutesText(d.minutes)}</td>
                <td aria-hidden="true"><Bar share={d.minutes / top} color="var(--accent)" /></td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </div>
  );
}
