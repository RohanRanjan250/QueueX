import { useEffect, useState } from 'react';
import { api, rupees, serverNow, syncClock } from '../api';

type SaleView = { id: number; name: string; pricePaise: number; initialStock: number; startsAtMs: number; status: string };

export function Home() {
  const [sales, setSales] = useState<SaleView[] | null>(null);
  const [, tick] = useState(0);

  useEffect(() => {
    syncClock(3);
    api<SaleView[]>('/api/sales', { retries: 3 }).then(setSales).catch(() => setSales([]));
    const t = setInterval(() => tick((n) => n + 1), 1000);
    return () => clearInterval(t);
  }, []);

  if (!sales) return <p className="muted">Loading drops…</p>;
  if (!sales.length) return <section className="card"><h1>No drops right now</h1>
    <p className="muted">An admin can create one from the Admin page.</p></section>;

  return (
    <section>
      <h1>Upcoming drops</h1>
      <div className="grid">
        {sales.map((s) => (
          <a key={s.id} href={`#/sale/${s.id}`} className="card sale-card">
            <span className="badge">{s.status}</span>
            <h2>{s.name}</h2>
            <p>{rupees(s.pricePaise)} · {s.initialStock.toLocaleString()} pairs · one per customer</p>
            <p className="muted">{s.startsAtMs > serverNow() ? 'Opens in ' + formatIn(s.startsAtMs - serverNow())
              : 'Open now'}</p>
          </a>
        ))}
      </div>
    </section>
  );
}

export function formatIn(ms: number) {
  const s = Math.max(0, Math.ceil(ms / 1000));
  const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), sec = s % 60;
  return (h ? h + 'h ' : '') + (h || m ? m + 'm ' : '') + sec + 's';
}
