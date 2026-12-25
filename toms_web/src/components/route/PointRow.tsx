import { useSortable } from '@dnd-kit/sortable';
import { CSS } from '@dnd-kit/utilities';
import { GripVertical, Spline, Trash2 } from 'lucide-react';
import type { DraftPoint } from '../../lib/routeDraft';

const iconButton = { background: 'transparent', border: 'none', color: 'var(--text-secondary)', padding: 4, display: 'grid', cursor: 'pointer' } as const;

interface Props {
  point: DraftPoint;
  /** 1, 2, 3 ... for a stop; null for a shaping point. */
  number: number | null;
  selected: boolean;
  twin: boolean;
  onSelect: () => void;
  onRename: (name: string) => void;
  onRadius: (metres: number) => void;
  onRemove: () => void;
  onMakeShape: () => void;
}

/** One line of the list beside the map: a numbered stop, or a slim row for a shaping point. */
export default function PointRow({ point, number, selected, twin, onSelect, onRename, onRadius, onRemove, onMakeShape }: Props) {
  const { attributes, listeners, setNodeRef, setActivatorNodeRef, transform, transition } = useSortable({ id: point.key });
  const what = number === null ? 'shaping point' : `stop ${number}${point.name.trim() ? `, ${point.name.trim()}` : ''}`;
  const unnamed = number !== null && point.name.trim() === '';

  return (
    <li
      ref={setNodeRef}
      // Working in a row selects it, so the map shows the point being edited.
      onFocusCapture={() => !selected && onSelect()}
      aria-current={selected || undefined}
      style={{
        transform: CSS.Transform.toString(transform), transition, listStyle: 'none',
        padding: number === null ? '2px 12px' : '8px 12px',
        borderBottom: '1px solid var(--border)',
        background: selected ? 'var(--bg-hover)' : 'var(--bg-card)',
      }}
    >
      <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
        <button type="button" ref={setActivatorNodeRef} {...attributes} {...listeners} aria-label={`Move ${what}`} style={{ ...iconButton, cursor: 'grab', touchAction: 'none' }}>
          <GripVertical size={16} />
        </button>
        <button
          type="button"
          onClick={onSelect}
          aria-label={`Show ${what} on the map`}
          className="num"
          style={{ ...iconButton, minWidth: 24, fontWeight: 600, color: 'var(--text-primary)', font: 'inherit', placeItems: 'center' }}
        >
          {number ?? <Spline size={14} aria-hidden="true" />}
        </button>
        {number === null ? (
          <span style={{ flex: 1, fontSize: 12, color: 'var(--text-secondary)' }}>Shaping point</span>
        ) : (
          <input
            type="text"
            aria-label={`Name of stop ${number}`}
            aria-invalid={unnamed || undefined}
            value={point.name}
            maxLength={100}
            placeholder="Name this stop"
            onChange={(e) => onRename(e.target.value)}
            style={{
              flex: 1, minWidth: 0, padding: '4px 6px', borderRadius: 4, background: 'transparent', color: 'var(--text-primary)', font: 'inherit', fontWeight: 600,
              border: `1px solid ${unnamed ? 'var(--danger)' : selected ? 'var(--border-strong)' : 'transparent'}`,
            }}
          />
        )}
        {number !== null && !selected && <span className="num" style={{ fontSize: 12, color: 'var(--text-secondary)' }}>{point.radius_m} m</span>}
        <button type="button" onClick={onRemove} aria-label={`Remove ${what}`} style={iconButton}>
          <Trash2 size={16} />
        </button>
      </div>
      {twin && <p style={{ fontSize: 12, color: 'var(--warning)', paddingLeft: 64 }}>Another stop on this path has the same name.</p>}
      {number !== null && selected && (
        <div style={{ paddingLeft: 64, marginTop: 6, display: 'grid', gap: 8, justifyItems: 'start' }}>
          <label style={{ display: 'flex', alignItems: 'center', gap: 8, fontSize: 12, color: 'var(--text-secondary)', width: '100%' }}>
            Radius
            <input
              type="range" min={20} max={Math.max(300, point.radius_m)} step={10}
              value={point.radius_m}
              onChange={(e) => onRadius(Number(e.target.value))}
              style={{ flex: 1, accentColor: 'var(--accent)' }}
            />
            <span className="num" style={{ minWidth: 44, textAlign: 'right', color: 'var(--text-primary)' }}>{point.radius_m} m</span>
          </label>
          <button type="button" onClick={onMakeShape} style={{ ...iconButton, padding: 0, font: 'inherit', fontSize: 12, textDecoration: 'underline' }}>
            Not a stop: make it a shaping point
          </button>
        </div>
      )}
    </li>
  );
}
