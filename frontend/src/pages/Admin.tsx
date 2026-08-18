import { FormEvent, useEffect, useRef, useState } from 'react';
import { api, ApiError, rupees } from '../api';
import { LiveChart, Point } from '../components/LiveChart';

type Stats = Record<string, number>;
type Sample = { t: number; s: Stats; rates: Record<string, number> };
type SaleRow = { id: number; name: string; initialStock: number; pricePaise: number; startsAt: string; status: string; benchStrategy: string };

const HISTORY = 120;
const STRATEGIES = ['NAIVE', 'PESSIMISTIC', 'CONDITIONAL', 'OPTIMISTIC', 'REDIS_LUA', 'SHARDED'];

export function Admin() {
  const [key, setKey] = useState(localStorage.getItem('qx.adminKey') || '');
  const [sales, setSales] = useState<SaleRow[]>([]);
  const [selected, setSelected] = useState<number | null>(null);
  const [error, setError] = useState('');

  async function load() {
    try {
      const list = await api<SaleRow[]>('/admin/sales', { admin: true });
      setSales(list);
      setError('');
      if (list.length && selected === null) setSelected(list[0].id);
    } catch (e) {
      setError(e instanceof ApiError && e.status === 401 ? 'Wrong admin key' : 'Could not load sales');
    }
  }

  useEffect(() => { if (key) load(); /* eslint-disable-next-line react-hooks/exhaustive-deps */ }, []);

  if (!key || error === 'Wrong admin key') {
    return (
      <section className="card narrow">
        <h1>Admin</h1>
        <form className="stack" onSubmit={(e) => { e.preventDefault(); localStorage.setItem('qx.adminKey', key); load(); }}>
          <label>Admin key<input type="password" value={key} onChange={(e) => setKey(e.target.value)} /></label>
          {error && <p className="error">{error}</p>}
          <button className="primary">Open dashboard</button>
        </form>
      </section>
    );
  }

  return (
    <section>
      <div className="admin-head">
        <h1>Sale war room</h1>
        <select value={selected ?? ''} onChange={(e) => setSelected(Number(e.target.value))} aria-label="Sale">
          {sales.map((s) => <option key={s.id} value={s.id}>#{s.id} {s.name} ({s.status})</option>)}
        </select>
      </div>
      {error && <p className="error">{error}</p>}
      {selected !== null && <Dashboard key={selected} saleId={selected} sale={sales.find((s) => s.id === selected)} />}
      <CreateSale onCreated={(id) => { setSelected(id); load(); }} />
    </section>
  );
}

function Dashboard({ saleId, sale }: { saleId: number; sale?: SaleRow }) {
  const [history, setHistory] = useState<Sample[]>([]);
  const [stale, setStale] = useState(false);
  const [output, setOutput] = useState<string>('');
  const [showTable, setShowTable] = useState(false);
  const prev = useRef<Sample | null>(null);

  useEffect(() => {
    let alive = true;
    const poll = async () => {
      try {
        const s = await api<Stats>(`/admin/sales/${saleId}/stats`, { admin: true });
        if (!alive) return;
        const t = Date.now();
        const p = prev.current;
        const dt = p ? Math.max(0.2, (t - p.t) / 1000) : 1;
        const rate = (k: string) => (p ? Math.max(0, (s[k] - p.s[k]) / dt) : 0);
        const sample: Sample = {
          t, s, rates: {
            joins: rate('join'),
            reserves: p ? Math.max(0, (s.reserve_ok + s.reserve_soldout + s.reserve_dup
              - p.s.reserve_ok - p.s.reserve_soldout - p.s.reserve_dup) / dt) : 0,
            servingHits: rate('serving_hits'),
          },
        };
        prev.current = sample;
        setHistory((h) => [...h.slice(-(HISTORY - 1)), sample]);
        setStale(false);
      } catch {
        setStale(true); // keep showing the last numbers
      }
    };
    poll();
    const id = setInterval(poll, 1000);
    return () => { alive = false; clearInterval(id); };
  }, [saleId]);

  const now = history[history.length - 1]?.s;
  const series = (f: (x: Sample) => number): Point[] => history.map((x) => ({ t: x.t, v: f(x) }));

  async function action(label: string, path: string, body?: unknown) {
    setOutput(label + '…');
    try {
      const r = await api(path, { method: 'POST', body, admin: true });
      setOutput(label + ' ✓\n' + JSON.stringify(r, null, 2));
    } catch (e) {
      setOutput(label + ' failed: ' + (e instanceof ApiError ? `${e.code} ${e.message}` : String(e)));
    }
  }

  async function report() {
    setOutput('Building report…');
    try {
      setOutput(JSON.stringify(await api(`/admin/sales/${saleId}/report`, { admin: true }), null, 2));
    } catch (e) {
      setOutput('Report failed: ' + String(e));
    }
  }

  if (!now) return <p className="muted">Connecting…</p>;
  const violations = now.violations;

  return (
    <>
      {stale && <p className="warn" role="status">⚠ Stats are stale: the last request failed. Retrying every second.</p>}
      {now.paused === 1 && <p className="warn" role="status">⏸ Sale paused: recovering Redis state from Postgres.</p>}
      <div className="tiles">
        <Tile label="Stock left" value={now.stock} sub={`of ${now.initialStock.toLocaleString()}`} />
        <Tile label="Holds" value={now.holds} sub="awaiting payment" />
        <Tile label="Paid" value={now.paid} sub={sale ? rupees(now.paid * sale.pricePaise) : ''} />
        <Tile label="In queue" value={now.queueLength} sub={`${now.joined.toLocaleString()} joined`} />
        <Tile label="Now serving" value={now.serving} sub={`${now.admitRate}/s admitted`} />
        <div className={`tile status ${violations === 0 ? 'ok' : 'bad'}`}>
          <span className="tile-label">Invariant violations</span>
          <span className="tile-value mono">{violations === 0 ? '✓ 0' : '✕ ' + violations}</span>
          <span className="tile-sub">{violations === 0 ? 'oversold, double charges, lost sales: none' : 'see reconcile output'}</span>
        </div>
      </div>

      <div className="charts">
        <LiveChart title="Stock left" data={series((x) => x.s.stock)} />
        <LiveChart title="Queue joins" unit="/s" data={series((x) => x.rates.joins)} format={(v) => v.toFixed(0)} />
        <LiveChart title="Reserve attempts" unit="/s" data={series((x) => x.rates.reserves)} format={(v) => v.toFixed(0)} />
        <LiveChart title="Admit rate" unit="/s" data={series((x) => x.s.admitRate)} />
        <LiveChart title="Status polls reaching Java" unit="/s" data={series((x) => x.rates.servingHits)} format={(v) => v.toFixed(1)} />
        <LiveChart title="Order stream lag" data={series((x) => x.s.orderStreamLag)} />
      </div>

      <button className="link" onClick={() => setShowTable(!showTable)}>{showTable ? 'Hide' : 'Show'} data table</button>
      {showTable && (
        <div className="table-wrap">
          <table>
            <thead><tr><th>Time</th><th>Stock</th><th>Holds</th><th>Paid</th><th>Queue</th><th>Serving</th>
              <th>Joins/s</th><th>Reserves/s</th><th>Admit/s</th><th>Lag</th></tr></thead>
            <tbody>
              {history.slice(-15).reverse().map((x) => (
                <tr key={x.t}><td>{new Date(x.t).toLocaleTimeString()}</td><td>{x.s.stock}</td><td>{x.s.holds}</td>
                  <td>{x.s.paid}</td><td>{x.s.queueLength}</td><td>{x.s.serving}</td><td>{x.rates.joins.toFixed(0)}</td>
                  <td>{x.rates.reserves.toFixed(0)}</td><td>{x.s.admitRate}</td><td>{x.s.orderStreamLag}</td></tr>
              ))}
            </tbody>
          </table>
        </div>
      )}

      <div className="controls">
        <div className="control-group">
          <h3>Checks</h3>
          <button onClick={() => action('Reconcile', `/admin/sales/${saleId}/reconcile`)}>Reconcile now</button>
          <button onClick={report}>Post-sale report</button>
          <button onClick={() => action('Recover', `/admin/sales/${saleId}/recover`)}>Rebuild Redis from Postgres</button>
        </div>
        <div className="control-group">
          <h3>Benchmark strategy {sale && <span className="muted">({sale.benchStrategy})</span>}</h3>
          <div className="row wrap">
            {STRATEGIES.map((s) => (
              <button key={s} onClick={() => action('Strategy ' + s, `/admin/sales/${saleId}/strategy`, { strategy: s })}>{s}</button>
            ))}
          </div>
          <button onClick={() => action('Bench reset', `/admin/sales/${saleId}/bench/reset`)}>Reset benchmark stock</button>
        </div>
        <div className="control-group">
          <h3>Chaos (test only)</h3>
          <button onClick={() => action('Kill an instance', '/admin/chaos/kill-instance')}>Kill an app instance</button>
          <button onClick={() => action('Wipe Redis', `/admin/chaos/redis-wipe/${saleId}`)}>Wipe this sale in Redis</button>
          <button onClick={() => action('DB latency', '/admin/chaos/db-latency', { latencyMs: 500 })}>Postgres +500 ms</button>
          <button onClick={() => action('DB latency off', '/admin/chaos/db-latency', { latencyMs: 0 })}>Postgres latency off</button>
          <button onClick={() => action('Webhook chaos', '/admin/chaos/gateway',
            { duplicate_rate: 0.3, late_rate: 0.05, late_ms: 360000, failure_rate: 0.1, out_of_order_rate: 0.2, bad_signature_rate: 0.01 })}>
            Gateway chaos on</button>
          <button onClick={() => action('Webhook chaos off', '/admin/chaos/gateway',
            { duplicate_rate: 0, late_rate: 0, failure_rate: 0, out_of_order_rate: 0, bad_signature_rate: 0 })}>Gateway chaos off</button>
        </div>
      </div>
      {output && <pre className="output">{output}</pre>}
    </>
  );
}

function Tile({ label, value, sub }: { label: string; value: number; sub?: string }) {
  return (
    <div className="tile">
      <span className="tile-label">{label}</span>
      <span className="tile-value mono">{value.toLocaleString()}</span>
      {sub && <span className="tile-sub">{sub}</span>}
    </div>
  );
}

function CreateSale({ onCreated }: { onCreated: (id: number) => void }) {
  const [name, setName] = useState('Air QueueX 1');
  const [price, setPrice] = useState(9999);
  const [stock, setStock] = useState(500);
  const [hold, setHold] = useState(300);
  const [startsIn, setStartsIn] = useState(60);
  const [msg, setMsg] = useState('');

  async function submit(e: FormEvent) {
    e.preventDefault();
    try {
      const s = await api('/admin/sales', {
        method: 'POST', admin: true, body: {
          name, pricePaise: Math.round(price * 100), initialStock: stock, holdSeconds: hold,
          startsAt: new Date(Date.now() + startsIn * 1000).toISOString(),
        },
      });
      setMsg(`Created sale #${s.id}. Share #/sale/${s.id}`);
      onCreated(s.id);
    } catch (err) {
      setMsg(err instanceof ApiError ? err.message : 'Failed');
    }
  }

  return (
    <form className="card create" onSubmit={submit}>
      <h3>New sale</h3>
      <div className="row wrap">
        <label>Name<input value={name} onChange={(e) => setName(e.target.value)} required /></label>
        <label>Price (₹)<input type="number" min={1} value={price} onChange={(e) => setPrice(Number(e.target.value))} /></label>
        <label>Stock<input type="number" min={1} value={stock} onChange={(e) => setStock(Number(e.target.value))} /></label>
        <label>Hold (s)<input type="number" min={30} max={3600} value={hold} onChange={(e) => setHold(Number(e.target.value))} /></label>
        <label>Starts in (s)<input type="number" min={0} value={startsIn} onChange={(e) => setStartsIn(Number(e.target.value))} /></label>
        <button className="primary">Create</button>
      </div>
      {msg && <p className="muted">{msg}</p>}
    </form>
  );
}
