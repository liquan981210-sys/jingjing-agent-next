export function Tabs<T extends string>({
  items,
  value,
  onChange,
  stretch = false,
}: {
  items: readonly { id: T; label: string }[];
  value: T;
  onChange: (id: T) => void;
  stretch?: boolean;
}) {
  return (
    <div className="hx-tabs" style={stretch ? { display: 'flex', gap: 8 } : undefined}>
      {items.map((it) => (
        <button
          key={it.id}
          type="button"
          className={`hx-tab${value === it.id ? ' active' : ''}`}
          style={stretch ? { flex: 1 } : undefined}
          onClick={() => onChange(it.id)}
        >
          {it.label}
        </button>
      ))}
    </div>
  );
}
