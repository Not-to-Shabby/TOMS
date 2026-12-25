/** An on/off switch with its label. */
export default function Switch({ label, checked, onChange }: { label: string; checked: boolean; onChange: (on: boolean) => void }) {
  return (
    <button
      type="button"
      role="switch"
      aria-checked={checked}
      onClick={() => onChange(!checked)}
      style={{ display: 'flex', alignItems: 'center', gap: 8, background: 'transparent', border: 'none', color: 'var(--text-secondary)', font: 'inherit', fontSize: 12, cursor: 'pointer', flexShrink: 0 }}
    >
      {label}
      <span
        aria-hidden="true"
        style={{
          width: 32, height: 18, padding: 2, borderRadius: 9, display: 'flex',
          justifyContent: checked ? 'flex-end' : 'flex-start',
          background: checked ? 'var(--accent)' : 'transparent',
          border: `1px solid ${checked ? 'var(--accent)' : 'var(--border-strong)'}`,
        }}
      >
        <span style={{ width: 12, height: 12, borderRadius: 6, background: checked ? 'var(--bg-dark)' : 'var(--text-secondary)' }} />
      </span>
    </button>
  );
}
