import { useState, useEffect } from 'react';
import { Link } from 'react-router-dom';
import { TrendingUp, Users, Award, Calendar, AlertTriangle, ChevronDown, ChevronRight } from 'lucide-react';
import { api, downloadFile } from '../lib/api';
import LoadError from '../components/LoadError';
import OccupancySection from '../components/OccupancySection';
import { loadErrorMessage } from '../lib/loadError';
import { averagePartySize, categoryLabel, categoryShares, paidShare } from '../lib/format';


interface DailyRevenue {
  date: string;
  regular_revenue: number;
  discounted_revenue: number;
  discount_given: number;
  total_revenue: number;
  total_payments: number;
  total_trips: number;
  total_boardings: number;
  by_category: Record<string, number>;
  passengers_by_category: Record<string, number>;
}

interface UnaccountedTrip {
  trip_id: string;
  fare_cents: number;
  nfc_uid: string | null;
  card_state: string | null;
  occurred_at: string;
}

interface UnaccountedShift {
  shift_id: string;
  conductor: string | null;
  vehicle_id: string | null;
  route_id: string | null;
  started_at: string | null;
  ended_at: string | null;
  ended_by: string | null;
  unknown_trips: number;
  unknown_cents: number;
  trips: UnaccountedTrip[];
}

const BAR_COLORS = ['var(--accent)', 'var(--success)', 'var(--warning)', 'var(--danger)'];

export default function AnalyticsHome() {
  const [days, setDays] = useState<number>(7);
  const [data, setData] = useState<DailyRevenue[]>([]);
  const [loading, setLoading] = useState<boolean>(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [hoveredIndex, setHoveredIndex] = useState<number | null>(null);
  const [unaccounted, setUnaccounted] = useState<UnaccountedShift[]>([]);

  useEffect(() => {
    setLoading(true);
    setLoadError(null);
    api.get(`/analytics/revenue?days=${days}`)
      .then(res => {
        setData(res.data);
        setLoading(false);
      })
      .catch(err => {
        setLoadError(loadErrorMessage(err, 'the analytics'));
        setLoading(false);
      });
  }, [days, reloadKey]);

  useEffect(() => {
    api.get('/shifts/unaccounted')
      .then(res => setUnaccounted(res.data))
      .catch(err => console.error('Failed to fetch unaccounted fares', err));
  }, [reloadKey]);

  // Aggregate stats
  const shares = categoryShares(data);
  const totalRevenue = data.reduce((acc, curr) => acc + curr.total_revenue, 0);
  const totalRidership = data.reduce((acc, curr) => acc + curr.total_boardings, 0);
  const totalDiscounted = data.reduce((acc, curr) => acc + curr.discounted_revenue, 0);
  const avgDailyRevenue = data.length > 0 ? totalRevenue / data.length : 0;

  // Chart computations
  const maxRevenue = Math.max(...data.map(d => d.total_revenue), 100);
  
  // SVG coordinates generators
  const width = 800;
  const height = 300;
  const padding = 40;
  const chartWidth = width - padding * 2;
  const chartHeight = height - padding * 2;

  const points = data.map((d, index) => {
    const x = padding + (index / (data.length - 1 || 1)) * chartWidth;
    const y = padding + chartHeight - (d.total_revenue / maxRevenue) * chartHeight;
    return { x, y, data: d };
  });

  const linePath = points.map((p, i) => `${i === 0 ? 'M' : 'L'} ${p.x} ${p.y}`).join(' ');
  const areaPath = points.length > 0 
    ? `${linePath} L ${points[points.length - 1].x} ${height - padding} L ${points[0].x} ${height - padding} Z`
    : '';

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '24px', height: '100%', overflowY: 'auto', paddingRight: '4px' }}>
      <header className="glass-panel" style={{ padding: '24px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <div>
          <h2 style={{ fontSize: '28px', fontWeight: 700, margin: 0, color: 'var(--text-primary)' }}>Analytics</h2>
          <div style={{ color: 'var(--text-secondary)', marginTop: '4px' }}>How full the vehicles were, ridership, and fares</div>
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
          <button 
            onClick={() => { downloadFile('/export/audit', 'toms_audit_logs.csv').catch(() => alert('Export failed. Please try again.')); }}
            style={{ 
              padding: '8px 16px', 
              borderRadius: '8px', 
              background: 'transparent', 
              border: '1px solid var(--accent)', 
              color: 'var(--accent)', 
              cursor: 'pointer',
              fontWeight: 600,
              fontSize: '14px'
            }}
          >
            Export CSV
          </button>
          <span style={{ fontSize: '14px', color: 'var(--text-secondary)' }}>Timeframe:</span>
          <select 
            value={days} 
            onChange={(e) => setDays(Number(e.target.value))}
            style={{ 
              padding: '8px 16px', 
              borderRadius: '8px', 
              background: 'var(--bg-dark)', 
              color: 'var(--text-primary)', 
              border: '1px solid var(--border)',
              cursor: 'pointer',
              fontWeight: 600
            }}
          >
            <option value={7}>Last 7 Days</option>
            <option value={14}>Last 14 Days</option>
            <option value={30}>Last 30 Days</option>
          </select>
        </div>
      </header>
      <LoadError message={loadError} onRetry={() => setReloadKey((k) => k + 1)} />

      {/* Unaccounted fares: what a lost card (or a cleared alarm without a write-off) leaves behind.
          Money that never reached a payment, a write-off or a receipt, so it is warned in colour and
          every trip behind it is one click away. Zero stays quiet — no panel at all. */}
      <UnaccountedPanel shifts={unaccounted} />

      <OccupancySection days={days} />

      {/* Summary KPI Cards */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))', gap: '24px' }}>
        <div className="glass-panel" style={{ padding: '24px', display: 'flex', alignItems: 'center', gap: '16px' }}>
          <div style={{ width: '48px', height: '48px', borderRadius: '12px', background: 'var(--accent-glow)', display: 'flex', alignItems: 'center', justifyItems: 'center', justifyContent: 'center', color: 'var(--accent)' }}>
            <span style={{ fontSize: '24px', fontWeight: 700 }}>₱</span>
          </div>
          <div>
            <div style={{ color: 'var(--text-secondary)', fontSize: '13px' }}>Gross Revenue</div>
            <div style={{ fontSize: '24px', fontWeight: 800 }}>₱{totalRevenue.toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</div>
          </div>
        </div>

        <div className="glass-panel" style={{ padding: '24px', display: 'flex', alignItems: 'center', gap: '16px' }}>
          <div style={{ width: '48px', height: '48px', borderRadius: '12px', background: 'rgba(16, 185, 129, 0.15)', display: 'flex', alignItems: 'center', justifyItems: 'center', justifyContent: 'center', color: 'var(--success)' }}>
            <TrendingUp size={24} />
          </div>
          <div>
            <div style={{ color: 'var(--text-secondary)', fontSize: '13px' }}>Average Daily</div>
            <div style={{ fontSize: '24px', fontWeight: 800 }}>₱{avgDailyRevenue.toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</div>
          </div>
        </div>

        <div className="glass-panel" style={{ padding: '24px', display: 'flex', alignItems: 'center', gap: '16px' }}>
          <div style={{ width: '48px', height: '48px', borderRadius: '12px', background: 'rgba(245, 158, 11, 0.15)', display: 'flex', alignItems: 'center', justifyItems: 'center', justifyContent: 'center', color: 'var(--warning)' }}>
            <Users size={24} />
          </div>
          <div>
            <div style={{ color: 'var(--text-secondary)', fontSize: '13px' }}>Total Ridership</div>
            <div style={{ fontSize: '24px', fontWeight: 800 }}>{totalRidership} <span style={{ fontSize: '14px', color: 'var(--text-secondary)' }}>passengers</span></div>
          </div>
        </div>

        <div className="glass-panel" style={{ padding: '24px', display: 'flex', alignItems: 'center', gap: '16px' }}>
          <div style={{ width: '48px', height: '48px', borderRadius: '12px', background: 'rgba(239, 68, 68, 0.15)', display: 'flex', alignItems: 'center', justifyItems: 'center', justifyContent: 'center', color: 'var(--danger)' }}>
            <Award size={24} />
          </div>
          <div>
            <div style={{ color: 'var(--text-secondary)', fontSize: '13px' }}>Discount Absorption</div>
            <div style={{ fontSize: '24px', fontWeight: 800 }}>
              {totalRevenue > 0 ? ((totalDiscounted / totalRevenue) * 100).toFixed(1) : 0}%
            </div>
          </div>
        </div>
      </div>

      {/* Main Revenue Trend Chart */}
      <div className="glass-panel" style={{ padding: '24px', position: 'relative' }}>
        <h3 style={{ margin: '0 0 16px 0', fontSize: '18px', display: 'flex', alignItems: 'center', gap: '8px' }}>
          <Calendar size={18} /> Revenue Trend Over Time
        </h3>

        {loading ? (
          <div style={{ height: '300px', display: 'flex', alignItems: 'center', justifyContent: 'center', color: 'var(--text-secondary)' }}>
            Loading historical data...
          </div>
        ) : data.length === 0 ? (
          <div style={{ height: '300px', display: 'flex', alignItems: 'center', justifyContent: 'center', color: 'var(--text-secondary)' }}>
            No revenue recorded for this period.
          </div>
        ) : (
          <div style={{ position: 'relative', width: '100%' }}>
            <svg viewBox={`0 0 ${width} ${height}`} style={{ width: '100%', height: 'auto', overflow: 'visible' }}>
              {/* Grid Lines */}
              {Array.from({ length: 5 }).map((_, i) => {
                const y = padding + (i / 4) * chartHeight;
                const value = maxRevenue - (i / 4) * maxRevenue;
                return (
                  <g key={i}>
                    <line x1={padding} y1={y} x2={width - padding} y2={y} stroke="var(--border)" strokeDasharray="4 4" />
                    <text x={padding - 8} y={y + 4} fill="var(--text-secondary)" fontSize="10px" textAnchor="end">
                      ₱{value.toFixed(0)}
                    </text>
                  </g>
                );
              })}

              {/* Area path with beautiful gradient */}
              <defs>
                <linearGradient id="chartGradient" x1="0" y1="0" x2="0" y2="1">
                  <stop offset="0%" stopColor="var(--accent)" stopOpacity="0.4" />
                  <stop offset="100%" stopColor="var(--accent)" stopOpacity="0.0" />
                </linearGradient>
              </defs>
              <path d={areaPath} fill="url(#chartGradient)" />

              {/* Line path */}
              <path d={linePath} fill="none" stroke="var(--accent)" strokeWidth="3" strokeLinecap="round" />

              {/* Interactive interactive nodes */}
              {points.map((p, i) => (
                <circle 
                  key={i} 
                  cx={p.x} 
                  cy={p.y} 
                  r={hoveredIndex === i ? 6 : 4} 
                  fill={hoveredIndex === i ? 'var(--accent)' : 'var(--bg-dark)'} 
                  stroke="var(--accent)" 
                  strokeWidth="2"
                  style={{ cursor: 'pointer', transition: 'all 0.1s' }}
                  onMouseEnter={() => setHoveredIndex(i)}
                  onMouseLeave={() => setHoveredIndex(null)}
                />
              ))}

              {/* X Axis Labels */}
              {data.map((d, index) => {
                // Show less labels if date range is wide
                if (data.length > 8 && index % 2 !== 0) return null;
                const x = padding + (index / (data.length - 1 || 1)) * chartWidth;
                const formattedDate = new Date(d.date).toLocaleDateString(undefined, { month: 'short', day: 'numeric' });
                return (
                  <text key={index} x={x} y={height - padding + 20} fill="var(--text-secondary)" fontSize="10px" textAnchor="middle">
                    {formattedDate}
                  </text>
                );
              })}
            </svg>

            {/* Hover Tooltip display */}
            {hoveredIndex !== null && points[hoveredIndex] && (
              <div style={{
                position: 'absolute',
                top: `${points[hoveredIndex].y - 90}px`,
                left: `${(points[hoveredIndex].x / width) * 100}%`,
                transform: 'translateX(-50%)',
                background: 'rgba(18, 24, 38, 0.9)',
                border: '1px solid var(--accent)',
                borderRadius: '8px',
                padding: '12px',
                color: 'var(--text-primary)',
                fontSize: '12px',
                zIndex: 10,
                boxShadow: '0 4px 12px rgba(0,0,0,0.5)',
                pointerEvents: 'none',
                minWidth: '150px'
              }}>
                <div style={{ fontWeight: 700, marginBottom: '4px', borderBottom: '1px solid var(--border)', paddingBottom: '4px' }}>
                  {new Date(points[hoveredIndex].data.date).toLocaleDateString(undefined, { weekday: 'short', month: 'short', day: 'numeric' })}
                </div>
                <div style={{ color: 'var(--accent)', fontWeight: 800, fontSize: '14px', marginBottom: '4px' }}>
                  ₱{points[hoveredIndex].data.total_revenue.toLocaleString(undefined, { minimumFractionDigits: 2 })}
                </div>
                <div style={{ color: 'var(--text-secondary)' }}>
                  Paid trips: {points[hoveredIndex].data.total_payments} of {points[hoveredIndex].data.total_trips} · Passengers: {points[hoveredIndex].data.total_boardings}
                </div>
                <div style={{ color: 'var(--text-secondary)' }}>
                  Regular: ₱{points[hoveredIndex].data.regular_revenue.toFixed(0)}
                </div>
              </div>
            )}
          </div>
        )}
      </div>

      {/* Demographics and Passenger Type Breakdown */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(320px, 1fr))', gap: '24px', marginBottom: '24px' }}>
        {/* Ticket Split */}
        <div className="glass-panel" style={{ padding: '24px' }}>
          <h3 style={{ margin: '0 0 20px 0', fontSize: '18px' }}>Passenger Demographic Split</h3>
          <div style={{ display: 'flex', flexDirection: 'column', gap: '16px' }}>
            {shares.length === 0 && <div style={{ color: 'var(--text-secondary)' }}>No paid trips in this period.</div>}
            {shares.map((share, i) => (
              <div key={share.category}>
                <div style={{ display: 'flex', justifyContent: 'space-between', fontSize: '14px', marginBottom: '8px' }}>
                  <span style={{ color: 'var(--text-primary)', fontWeight: 600 }}>{categoryLabel(share.category)}</span>
                  <span style={{ color: 'var(--text-secondary)' }}>₱{share.revenue.toLocaleString()} ({share.percent.toFixed(0)}%)</span>
                </div>
                <div style={{ height: '8px', background: 'var(--bg-dark)', borderRadius: '4px', overflow: 'hidden' }}>
                  <div style={{ width: `${share.percent}%`, height: '100%', background: BAR_COLORS[i % BAR_COLORS.length] }} />
                </div>
              </div>
            ))}
          </div>
        </div>

        {/* Operating Insights */}
        <div className="glass-panel" style={{ padding: '24px' }}>
          <h3 style={{ margin: '0 0 20px 0', fontSize: '18px' }}>Operational Insights</h3>
          <div style={{ display: 'flex', flexDirection: 'column', gap: '16px' }}>
            <div style={{ display: 'flex', justifyContent: 'space-between', paddingBottom: '12px', borderBottom: '1px solid var(--border)' }}>
              <span style={{ color: 'var(--text-secondary)' }}>Avg. Paid Trips per Day</span>
              <span style={{ fontWeight: 700 }}>{data.length > 0 ? (data.reduce((acc, curr) => acc + curr.total_payments, 0) / data.length).toFixed(1) : 0} sales</span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between', paddingBottom: '12px', borderBottom: '1px solid var(--border)' }}>
              <span style={{ color: 'var(--text-secondary)' }}>Avg. Passengers per Trip</span>
              <span style={{ fontWeight: 700 }}>{averagePartySize(data).toFixed(1)}</span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between', paddingBottom: '12px', borderBottom: '1px solid var(--border)' }}>
              <span style={{ color: 'var(--text-secondary)' }}>Payment Conversion Rate</span>
              <span style={{ fontWeight: 700, color: 'var(--success)' }}>
                {paidShare(data).toFixed(1)}%
              </span>
            </div>
            <div style={{ display: 'flex', justifyContent: 'space-between', paddingBottom: '12px', borderBottom: '1px solid var(--border)' }}>
              <span style={{ color: 'var(--text-secondary)' }}>Average Paid Trip Value</span>
              <span style={{ fontWeight: 700, color: 'var(--accent)' }}>
                ₱{data.reduce((acc, curr) => acc + curr.total_payments, 0) > 0 ? (totalRevenue / data.reduce((acc, curr) => acc + curr.total_payments, 0)).toFixed(2) : 0}
              </span>
            </div>
          </div>
        </div>
      </div>
    </div>
  );
}

/** One shift's unaccounted fares, warned in colour, with the trips behind the amount one click away. */
function UnaccountedPanel({ shifts }: { shifts: UnaccountedShift[] }) {
  const [openShiftId, setOpenShiftId] = useState<string | null>(null);
  if (shifts.length === 0) return null;

  return (
    <div className="glass-panel" style={{ padding: '24px', border: '1px solid var(--danger)' }}>
      <h3 style={{ margin: '0 0 4px 0', fontSize: '18px', display: 'flex', alignItems: 'center', gap: '8px', color: 'var(--danger)' }}>
        <AlertTriangle size={18} /> Unaccounted fares
      </h3>
      <div style={{ color: 'var(--text-secondary)', fontSize: '13px', marginBottom: '16px' }}>
        Fares not collected and not written off, with the card no longer out. Often a lost card.
      </div>
      <div style={{ display: 'flex', flexDirection: 'column', gap: '12px' }}>
        {shifts.map(shift => {
          const open = openShiftId === shift.shift_id;
          const when = shift.started_at ? new Date(shift.started_at).toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' }) : 'unknown date';
          return (
            <div key={shift.shift_id} style={{ border: '1px solid var(--border)', borderRadius: '8px', padding: '16px' }}>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: '16px' }}>
                <div style={{ cursor: 'pointer' }} onClick={() => setOpenShiftId(open ? null : shift.shift_id)}>
                  <div style={{ fontWeight: 700 }}>
                    {shift.conductor || 'Unknown conductor'}{shift.vehicle_id ? ` · vehicle ${shift.vehicle_id}` : ''}
                  </div>
                  <div style={{ color: 'var(--text-secondary)', fontSize: '13px', marginTop: '2px' }}>
                    {when}{shift.ended_at ? ` · ended by ${shift.ended_by || 'unknown'}` : ' · still open'}
                  </div>
                </div>
                <div style={{ textAlign: 'right' }}>
                  <div style={{ fontSize: '22px', fontWeight: 800, color: 'var(--danger)' }}>
                    ₱{(shift.unknown_cents / 100).toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })}
                  </div>
                  <div
                    style={{ color: 'var(--text-secondary)', fontSize: '12px', display: 'flex', alignItems: 'center', gap: '4px', justifyContent: 'flex-end', cursor: 'pointer' }}
                    onClick={() => setOpenShiftId(open ? null : shift.shift_id)}
                  >
                    {shift.unknown_trips} {shift.unknown_trips === 1 ? 'trip' : 'trips'}
                    <span style={{ display: 'inline-flex', alignItems: 'center' }}>
                      {open ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
                    </span>
                  </div>
                </div>
              </div>
              {open && (
                <div style={{ marginTop: '12px', borderTop: '1px solid var(--border)', paddingTop: '12px', display: 'flex', flexDirection: 'column', gap: '8px' }}>
                  {shift.trips.map(trip => (
                    <div key={trip.trip_id} style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', fontSize: '13px' }}>
                      <span style={{ color: 'var(--text-secondary)' }}>
                        {new Date(trip.occurred_at).toLocaleString(undefined, { dateStyle: 'short', timeStyle: 'short' })}
                        {trip.card_state ? ` · ${trip.card_state.replace(/_/g, ' ').toLowerCase()}` : ''}
                        {trip.nfc_uid ? ` · ${trip.nfc_uid}` : ''}
                      </span>
                      <span style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
                        <span style={{ fontWeight: 700, color: 'var(--danger)' }}>
                          ₱{(trip.fare_cents / 100).toFixed(2)}
                        </span>
                        <Link to={`/audit?search=${trip.trip_id}`} style={{ color: 'var(--accent)' }}>
                          audit →
                        </Link>
                      </span>
                    </div>
                  ))}
                </div>
              )}
            </div>
          );
        })}
      </div>
    </div>
  );
}
