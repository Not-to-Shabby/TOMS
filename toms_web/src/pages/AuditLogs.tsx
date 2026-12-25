import { Fragment, useState, useEffect } from 'react';
import { useSearchParams } from 'react-router-dom';
import { Search, Calendar, ChevronDown, ChevronLeft, ChevronRight, RefreshCw } from 'lucide-react';
import { api, downloadFile } from '../lib/api';
import LoadError from '../components/LoadError';
import { loadErrorMessage } from '../lib/loadError';
import { categoryLabel, channelLabel, eventLabel, partyText, pesos, shortId, tripStops } from '../lib/format';


interface LogEvent {
  id: number;
  event_id: string;
  event_type: string;
  timestamp: string;
  clock_suspect: boolean;
  vehicle_id: string | null;
  device_id: string;
  delivery_channel: string;
  card_uuid: string | null;
  nfc_uid: string | null;
  card_state: string | null;
  boarding_stop_id: string | null;
  declared_destination_stop_id: string | null;
  actual_destination_stop_id: string | null;
  boarding_stop_name?: string | null;
  declared_destination_stop_name?: string | null;
  actual_destination_stop_name?: string | null;
  discount_category_id: string | null;
  computed_fare_centavos: number | null;
  fare_centavos: number | null;
  discount_centavos: number | null;
  fare_version: number | null;
  override_reason: string | null;
  gps_lat: number | null;
  gps_lon: number | null;
  gps_accuracy_m: number | null;
  passenger_count: number;
  passengers: { categoryId: string | null; count: number; fareCentavos: number }[];
}

interface PaginationMetadata {
  total: number;
  page: number;
  limit: number;
  totalPages: number;
}

export default function AuditLogs() {
  const [logs, setLogs] = useState<LogEvent[]>([]);
  const [metadata, setMetadata] = useState<PaginationMetadata>({ total: 0, page: 1, limit: 15, totalPages: 1 });
  const [searchParams] = useSearchParams();
  const [search, setSearch] = useState<string>(searchParams.get('search') || '');
  const [startDate, setStartDate] = useState<string>('');
  const [endDate, setEndDate] = useState<string>('');
  const [loading, setLoading] = useState<boolean>(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [openId, setOpenId] = useState<number | null>(null);

  const fetchLogs = (pageToFetch: number = 1, forceSearch?: string) => {
    setLoading(true);
    setLoadError(null);
    const searchQuery = forceSearch !== undefined ? forceSearch : search;
    let params: any = {
      page: pageToFetch,
      limit: metadata.limit,
      search: searchQuery
    };
    if (startDate) params.startDate = `${startDate}T00:00:00.000Z`;
    if (endDate) params.endDate = `${endDate}T23:59:59.000Z`;

    api.get(`/audit/logs`, { params })
      .then(res => {
        setLogs(res.data.logs);
        setMetadata(res.data.metadata);
        setLoading(false);
      })
      .catch(err => {
        setLoadError(loadErrorMessage(err, 'the audit log'));
        setLoading(false);
      });
  };

  useEffect(() => {
    const s = searchParams.get('search');
    if (s !== null) {
      setSearch(s);
      fetchLogs(1, s);
    } else {
      fetchLogs(1);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [startDate, endDate, searchParams.get('search')]);

  const handleSearchSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    fetchLogs(1);
  };

  const handlePageChange = (newPage: number) => {
    if (newPage >= 1 && newPage <= metadata.totalPages) {
      fetchLogs(newPage);
    }
  };

  const [exportNote, setExportNote] = useState<string | null>(null);
  const exportCsv = async () => {
    setExportNote(null);
    try {
      const { truncated } = await downloadFile('/export/audit', 'toms_audit_logs.csv');
      if (truncated) setExportNote('Export was cut at 50,000 rows. Narrow the data or ask for a full export.');
    } catch {
      setExportNote('Export failed. Please try again.');
    }
  };

  return (
    <div className="audit-page">
      {exportNote && <div role="status" style={{ color: 'var(--warning)' }}>{exportNote}</div>}
      <header className="glass-panel" style={{ padding: '24px', display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <div>
          <h2 style={{ fontSize: '28px', fontWeight: 700, margin: 0, color: 'var(--text-primary)' }}>Conductor Transaction Audit Logs</h2>
          <div style={{ color: 'var(--text-secondary)', marginTop: '4px' }}>Searchable database of every physical boarding, payment, and alighting event</div>
        </div>
        <div style={{ display: 'flex', gap: '12px' }}>
          <button 
            onClick={() => exportCsv()}
            style={{ 
              background: 'transparent', 
              border: '1px solid var(--accent)', 
              borderRadius: '8px', 
              color: 'var(--accent)', 
              padding: '8px 16px',
              display: 'flex',
              alignItems: 'center',
              gap: '8px',
              cursor: 'pointer',
              fontWeight: 600
            }}
          >
            Export CSV
          </button>
          <button 
            onClick={() => fetchLogs(metadata.page)} 
            disabled={loading}
            style={{ 
              background: 'transparent', 
              border: '1px solid var(--border)', 
              borderRadius: '8px', 
              color: 'var(--text-primary)', 
              padding: '8px 16px',
              display: 'flex',
              alignItems: 'center',
              gap: '8px',
              cursor: 'pointer'
            }}
          >
            <RefreshCw size={16} className={loading ? 'spin-anim' : ''} /> Refresh
          </button>
        </div>
      </header>
      <LoadError message={loadError} onRetry={() => fetchLogs(1)} />

      {/* Filter and Search Panel */}
      <div className="glass-panel" style={{ padding: '20px' }}>
        <form onSubmit={handleSearchSubmit} style={{ display: 'flex', flexWrap: 'wrap', gap: '16px', alignItems: 'center' }}>
          {/* Search Box */}
          <div style={{ flex: 2, minWidth: '260px', position: 'relative' }}>
            <input 
              type="text" 
              placeholder="Search by UID, Bus ID, Stop or Ticket type..." 
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              style={{
                width: '100%',
                padding: '10px 16px 10px 40px',
                borderRadius: '8px',
                background: 'var(--bg-dark)',
                color: 'var(--text-primary)',
                border: '1px solid var(--border)',
                outline: 'none'
              }}
            />
            <Search size={18} style={{ position: 'absolute', left: '14px', top: '12px', color: 'var(--text-secondary)' }} />
          </div>

          {/* Date Range Start */}
          <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
            <Calendar size={16} style={{ color: 'var(--text-secondary)' }} />
            <input 
              type="date" 
              value={startDate}
              onChange={(e) => setStartDate(e.target.value)}
              style={{
                padding: '10px 12px',
                borderRadius: '8px',
                background: 'var(--bg-dark)',
                color: 'var(--text-primary)',
                border: '1px solid var(--border)',
                outline: 'none'
              }}
            />
          </div>

          <span style={{ color: 'var(--text-secondary)' }}>to</span>

          {/* Date Range End */}
          <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
            <Calendar size={16} style={{ color: 'var(--text-secondary)' }} />
            <input 
              type="date" 
              value={endDate}
              onChange={(e) => setEndDate(e.target.value)}
              style={{
                padding: '10px 12px',
                borderRadius: '8px',
                background: 'var(--bg-dark)',
                color: 'var(--text-primary)',
                border: '1px solid var(--border)',
                outline: 'none'
              }}
            />
          </div>

          <button type="submit" className="btn-primary" style={{ padding: '10px 24px', fontSize: '14px' }}>
            Search Logs
          </button>
        </form>
      </div>

      {/* Main Logs Table */}
      <div className="glass-panel audit-panel">
        <div style={{ flex: 1, overflowY: 'auto' }}>
          <table className="audit-table">
            <thead>
              <tr>
                <th>Time</th>
                <th>Vehicle</th>
                <th>Event</th>
                <th>Card</th>
                <th>Fare</th>
                <th>From – To</th>
                <th aria-label="Details" />
              </tr>
            </thead>
            <tbody>
              {loading || logs.length === 0 ? (
                <tr>
                  <td colSpan={7} style={{ textAlign: 'center', padding: '60px', color: 'var(--text-secondary)' }}>
                    {loading ? 'Loading audit trail database...' : 'No matching audit log records found.'}
                  </td>
                </tr>
              ) : (
                logs.map(log => {
                  const open = openId === log.id;
                  const toggle = () => setOpenId(open ? null : log.id);
                  const time = new Date(log.timestamp).toLocaleDateString(undefined, {
                    month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit'
                  });
                  const label = eventLabel(log.event_type, log.card_state);
                  return (
                    <Fragment key={log.id}>
                      <tr className="audit-row" onClick={toggle}>
                        <td className="num" style={{ whiteSpace: 'nowrap' }}>{time}</td>
                        <td style={{ fontWeight: 600 }}>{log.vehicle_id ?? 'Unassigned'}</td>
                        <td style={{ fontWeight: 600, color: eventColor(log) }}>{label}</td>
                        <td className="mono">{log.nfc_uid || '-'}</td>
                        <td className="num" style={{ whiteSpace: 'nowrap' }}>{pesos(log.fare_centavos)}</td>
                        <td style={{ color: 'var(--text-secondary)' }}>{tripStops(log)}</td>
                        <td style={{ textAlign: 'right' }}>
                          <button
                            type="button"
                            aria-expanded={open}
                            aria-controls={open ? `log-${log.id}` : undefined}
                            aria-label={`Details of ${label}, ${time}`}
                            onClick={(e) => { e.stopPropagation(); toggle(); }}
                            className="audit-toggle"
                          >
                            {open ? <ChevronDown size={18} /> : <ChevronRight size={18} />}
                          </button>
                        </td>
                      </tr>
                      {open && (
                        <tr id={`log-${log.id}`}>
                          <td colSpan={7} className="audit-detail-cell"><LogDetails log={log} /></td>
                        </tr>
                      )}
                    </Fragment>
                  );
                })
              )}
            </tbody>
          </table>
        </div>

        {/* Pagination Footer */}
        <div style={{ 
          padding: '16px 24px', 
          borderTop: '1px solid var(--border)', 
          background: 'rgba(0,0,0,0.1)',
          display: 'flex', 
          justifyContent: 'space-between', 
          alignItems: 'center' 
        }}>
          <div style={{ fontSize: '14px', color: 'var(--text-secondary)' }}>
            Showing <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {logs.length > 0 ? (metadata.page - 1) * metadata.limit + 1 : 0}
            </span> to <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>
              {Math.min(metadata.page * metadata.limit, metadata.total)}
            </span> of <span style={{ fontWeight: 600, color: 'var(--text-primary)' }}>{metadata.total}</span> records
          </div>
          
          <div style={{ display: 'flex', gap: '8px' }}>
            <button 
              disabled={metadata.page === 1}
              onClick={() => handlePageChange(metadata.page - 1)}
              style={{
                background: 'var(--bg-dark)',
                color: 'var(--text-primary)',
                border: '1px solid var(--border)',
                borderRadius: '6px',
                padding: '6px 12px',
                display: 'flex',
                alignItems: 'center',
                cursor: 'pointer',
                opacity: metadata.page === 1 ? 0.4 : 1
              }}
            >
              <ChevronLeft size={16} /> Prev
            </button>
            <button 
              disabled={metadata.page === metadata.totalPages}
              onClick={() => handlePageChange(metadata.page + 1)}
              style={{
                background: 'var(--bg-dark)',
                color: 'var(--text-primary)',
                border: '1px solid var(--border)',
                borderRadius: '6px',
                padding: '6px 12px',
                display: 'flex',
                alignItems: 'center',
                cursor: 'pointer',
                opacity: metadata.page === metadata.totalPages ? 0.4 : 1
              }}
            >
              Next <ChevronRight size={16} />
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}

/** Red and amber only for what someone should look at; everything else stays neutral. */
function eventColor(log: LogEvent): string {
  if (log.event_type === 'alarm' || log.card_state === 'LOST' || log.card_state === 'RETURNED_UNPAID') return 'var(--danger)';
  if (log.event_type === 'fare_written_off' || log.event_type === 'conductor_released_unpaid') return 'var(--warning)';
  return 'var(--text-primary)';
}

/** Everything about one event that is not in the table, with the raw codes as the phone sent them. */
function LogDetails({ log }: { log: LogEvent }) {
  const gps = log.gps_lat !== null && log.gps_lon !== null
    ? `${log.gps_lat.toFixed(5)}, ${log.gps_lon.toFixed(5)}${log.gps_accuracy_m !== null ? ` ±${Math.round(log.gps_accuracy_m)} m` : ''}`
    : 'no fix';
  const isTrip = log.event_type === 'trip_created';
  const fields: [string, string, boolean?][] = [
    ['Event code', log.event_type + (log.card_state ? `: ${log.card_state}` : ''), true],
    ['Full time', new Date(log.timestamp).toLocaleString() + (log.clock_suspect ? ' (phone clock looked wrong; server time used)' : '')],
    ['Device', log.device_id, true],
    ['Channel', `${channelLabel(log.delivery_channel)} (${log.delivery_channel})`],
    ['Passengers', isTrip ? partyText(log.passengers, log.passenger_count) : '-'],
    ['Discount', log.discount_centavos ? `${pesos(log.discount_centavos)}${log.discount_category_id ? ` (${categoryLabel(log.discount_category_id)})` : ''}` : '-'],
    ['Fare computed', pesos(log.computed_fare_centavos)],
    ['Fare version', log.fare_version === null ? '-' : String(log.fare_version)],
    ['Override reason', log.override_reason ?? '-'],
    ['GPS', gps],
    ['Card ID (QR)', shortId(log.card_uuid, 13), true],
    ['Event ID', `${shortId(log.event_id)} (log #${log.id})`, true],
  ];
  return (
    <dl className="audit-detail">
      {fields.map(([name, value, mono]) => (
        <div key={name}>
          <dt>{name}</dt>
          <dd className={mono ? 'mono' : undefined}>{value}</dd>
        </div>
      ))}
      {isTrip && log.passengers?.length > 0 && (
        <div style={{ gridColumn: '1 / -1' }}>
          <dt>Passenger lines</dt>
          {log.passengers.map((p) => (
            <dd key={p.categoryId ?? 'regular'}>{p.count} × {categoryLabel(p.categoryId ?? 'regular')}: {pesos(p.fareCentavos, '₱0.00')}</dd>
          ))}
        </div>
      )}
    </dl>
  );
}
