import { Clock } from 'lucide-react';
import { DEFAULT_SCHEDULE, type Schedule } from '../../lib/routeDraft';
import Switch from './Switch';

const WEEKDAYS = ['mon', 'tue', 'wed', 'thu', 'fri', 'sat', 'sun'];

const field = { padding: '8px 10px', borderRadius: 'var(--radius)', background: 'var(--bg-dark)', color: 'var(--text-primary)', border: '1px solid var(--border)', font: 'inherit' };

/** The days and hours a path runs. Kept with the path; the phones are not sent it. */
export default function ScheduleEditor({ schedule, onChange }: { schedule: Schedule | null; onChange: (s: Schedule | null) => void }) {
  const days = schedule?.active_days.split(',').filter(Boolean) ?? [];
  const toggle = (day: string) => {
    const next = days.includes(day) ? days.filter((d) => d !== day) : [...days, day];
    onChange({ ...schedule!, active_days: WEEKDAYS.filter((d) => next.includes(d)).join(',') });
  };

  return (
    <section aria-label="Schedule" style={{ padding: '12px 24px', borderBottom: '1px solid var(--border)' }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', gap: 12 }}>
        <span style={{ display: 'flex', alignItems: 'center', gap: 6, fontWeight: 600, fontSize: 14 }}>
          <Clock size={16} aria-hidden="true" /> Schedule
        </span>
        <Switch label="Limit days and hours" checked={schedule !== null} onChange={(on) => onChange(on ? DEFAULT_SCHEDULE : null)} />
      </div>
      {schedule && (
        <div style={{ display: 'grid', gap: 12, marginTop: 12 }}>
          <div role="group" aria-label="Days" style={{ display: 'flex', gap: 6, flexWrap: 'wrap' }}>
            {WEEKDAYS.map((day) => {
              const on = days.includes(day);
              return (
                <button
                  key={day}
                  type="button"
                  aria-pressed={on}
                  onClick={() => toggle(day)}
                  style={{
                    padding: '4px 10px', borderRadius: 'var(--radius)', fontSize: 12, cursor: 'pointer', textTransform: 'capitalize',
                    border: `1px solid ${on ? 'var(--border-strong)' : 'var(--border)'}`,
                    background: on ? 'var(--bg-hover)' : 'transparent',
                    color: on ? 'var(--text-primary)' : 'var(--text-secondary)',
                    fontWeight: on ? 600 : 400,
                  }}
                >
                  {day}
                </button>
              );
            })}
          </div>
          <div style={{ display: 'flex', gap: 12 }}>
            {(['start_time', 'end_time'] as const).map((k) => (
              <label key={k} style={{ flex: 1, display: 'grid', gap: 4, fontSize: 12, color: 'var(--text-secondary)' }}>
                {k === 'start_time' ? 'From' : 'Until'}
                <input
                  type="time"
                  required
                  value={schedule[k]}
                  onChange={(e) => e.target.value && onChange({ ...schedule, [k]: e.target.value })}
                  style={field}
                />
              </label>
            ))}
          </div>
          <p style={{ fontSize: 12, color: 'var(--text-secondary)' }}>Kept here for reference. The phones are not sent schedules yet.</p>
        </div>
      )}
    </section>
  );
}
