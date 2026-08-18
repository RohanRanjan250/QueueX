import { useCallback, useEffect, useRef, useState } from 'react';
import { api, ApiError, jitter, rupees, serverNow, session, sleep, syncClock, uuid } from '../api';
import { solve } from '../pow';
import { formatIn } from './Home';

type Sale = { id: number; name: string; pricePaise: number; initialStock: number; holdSeconds: number; startsAtMs: number };
type Serving = { serving: number; soldOut: boolean; paused: boolean; remaining: number; admitRate: number; queueLength: number };
type Phase = 'loading' | 'countdown' | 'joining' | 'waiting' | 'turn' | 'reserving' | 'holding' | 'paying'
  | 'paid' | 'soldout' | 'lost' | 'error';

/** Per-sale, per-user memory, so a refresh never costs anyone their place, their hold or a double charge. */
function memory(saleId: number) {
  const prefix = `qx.${saleId}.${session.user?.userId}.`;
  return {
    get: (k: string) => localStorage.getItem(prefix + k),
    set: (k: string, v: string | number) => localStorage.setItem(prefix + k, String(v)),
    del: (...ks: string[]) => ks.forEach((k) => localStorage.removeItem(prefix + k)),
  };
}

export function SalePage({ saleId }: { saleId: number }) {
  const mem = useRef(memory(saleId)).current;
  const [sale, setSale] = useState<Sale | null>(null);
  const [phase, setPhase] = useState<Phase>('loading');
  const [position, setPosition] = useState<number>(Number(mem.get('position') || 0));
  const [serving, setServing] = useState<Serving | null>(null);
  const [expiresAt, setExpiresAt] = useState<number>(Number(mem.get('expiresAt') || 0));
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [, setTick] = useState(0);
  const rid = mem.get('rid');

  useEffect(() => {
    const t = setInterval(() => setTick((n) => n + 1), 250);
    return () => clearInterval(t);
  }, []);

  // ---- start: load the sale, sync the clock, resume wherever this user left off
  useEffect(() => {
    (async () => {
      try {
        await syncClock();
        const s = await api<Sale>(`/api/sales/${saleId}`, { retries: 5 });
        setSale(s);
        if (mem.get('result')) setPhase(mem.get('result') as Phase);
        else if (mem.get('rid')) setPhase('holding');
        else if (mem.get('queueToken')) await join(true);
        else setPhase('countdown');
      } catch (e) {
        setNote(e instanceof ApiError ? e.message : 'Could not load the sale');
        setPhase('error');
      }
    })();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [saleId]);

  const finish = useCallback((p: Phase, message = '') => {
    mem.set('result', p);
    setNote(message);
    setPhase(p);
  }, [mem]);

  // ---- join the queue (idempotent: rejoining returns the same place)
  async function join(resume = false) {
    setPhase('joining');
    setNote('');
    try {
      const body: Record<string, string> = {};
      const qt = mem.get('queueToken');
      if (qt) body.queueToken = qt;
      if (!resume || !qt) {
        const ch = await api<{ challenge: string; difficultyBits: number }>(`/api/sales/${saleId}/queue/challenge`, { retries: 5 });
        if (ch.difficultyBits > 0) {
          setNote('Checking you are human…');
          body.challenge = ch.challenge;
          body.solution = await solve(ch.challenge, ch.difficultyBits);
        }
      }
      const r = await api(`/api/sales/${saleId}/queue/join`, { method: 'POST', body, retries: 8 });
      mem.set('queueToken', r.queueToken);
      mem.set('position', r.position);
      setPosition(r.position);
      setNote('');
      setPhase('waiting');
    } catch (e) {
      if (e instanceof ApiError && e.code === 'TOO_EARLY') { setPhase('countdown'); return; }
      if (e instanceof ApiError && e.code === 'SOLD_OUT') { finish('soldout'); return; }
      setNote(e instanceof ApiError ? e.message : 'Could not join, please try again');
      setPhase('countdown');
    }
  }

  // ---- waiting room: poll the one global number with jitter; never show an error wall
  useEffect(() => {
    if (phase !== 'waiting') return;
    let alive = true;
    (async () => {
      while (alive) {
        try {
          const s = await api<Serving>(`/api/sales/${saleId}/queue/serving`);
          if (!alive) return;
          setServing(s);
          if (s.soldOut) { finish('soldout'); return; }
          if (!s.paused && position > 0 && position <= s.serving) { await admit(); return; }
        } catch {
          // keep the last known state and quietly try again
        }
        await sleep(jitter(2000, 4000));
      }
    })();
    return () => { alive = false; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [phase, position]);

  async function admit() {
    try {
      const r = await api(`/api/sales/${saleId}/queue/admit`, {
        method: 'POST', body: { queueToken: mem.get('queueToken') }, retries: 6,
      });
      mem.set('purchaseToken', r.purchaseToken);
      setPhase('turn');
    } catch (e) {
      if (e instanceof ApiError && e.code === 'SOLD_OUT') finish('soldout');
      else setPhase('waiting');
    }
  }

  // ---- reserve: one Idempotency-Key per attempt, reused on every retry and refresh
  async function reserve() {
    setBusy(true);
    setPhase('reserving');
    let key = mem.get('idem');
    if (!key) { key = uuid(); mem.set('idem', key); }
    try {
      const r = await api(`/api/sales/${saleId}/reserve`, {
        method: 'POST', retries: 8,
        headers: { 'X-Purchase-Token': mem.get('purchaseToken') || '', 'Idempotency-Key': key },
      });
      mem.set('rid', r.reservationId);
      mem.set('expiresAt', r.expiresAtMs);
      setExpiresAt(r.expiresAtMs);
      setPhase('holding');
    } catch (e) {
      mem.del('idem');
      if (e instanceof ApiError && (e.code === 'SOLD_OUT' || e.code === 'SALE_ENDED')) finish('soldout');
      else if (e instanceof ApiError && e.code === 'PURCHASE_TOKEN_INVALID') { setPhase('waiting'); }
      else { setNote(e instanceof ApiError ? e.message : 'Please try again'); setPhase('turn'); }
    } finally {
      setBusy(false);
    }
  }

  // ---- holding / paying: follow the reservation's real status
  useEffect(() => {
    if ((phase !== 'holding' && phase !== 'paying') || !rid) return;
    let alive = true;
    (async () => {
      while (alive) {
        try {
          const s = await api(`/api/sales/${saleId}/reservations/${rid}`);
          if (!alive) return;
          setExpiresAt(s.expiresAtMs);
          if (s.status === 'PAID') { finish('paid'); return; }
          if (s.refunds?.length) { finish('lost', 'Your payment arrived after the hold ended. It is being refunded in full.'); return; }
          if (s.status === 'EXPIRED' || s.status === 'VOID') {
            finish('lost', s.status === 'VOID' ? 'Sorry, this pair could not be confirmed. Any payment is refunded.'
              : 'Your 5-minute hold ran out and the pair went back on sale.');
            return;
          }
          if (phase === 'paying' && s.paymentStatus === 'FAILED') {
            setNote('That payment failed. You can try again while your hold lasts.');
            setPhase('holding');
            return;
          }
        } catch (e) {
          if (e instanceof ApiError && e.status === 404) { finish('lost', 'This reservation no longer exists.'); return; }
        }
        await sleep(phase === 'paying' ? 1500 : 3000);
      }
    })();
    return () => { alive = false; };
  }, [phase, rid, saleId, finish]);

  async function pay(outcome: 'success' | 'fail') {
    setBusy(true);
    setNote('');
    try {
      const c = await api(`/api/sales/${saleId}/reservations/${rid}/checkout`, { method: 'POST', retries: 5 });
      await api(c.payUrl, { method: 'POST', body: { outcome }, retries: 3 });
      setPhase('paying');
    } catch (e) {
      setNote(e instanceof ApiError ? e.message : 'Payment could not start, please retry');
    } finally {
      setBusy(false);
    }
  }

  function startOver() {
    mem.del('queueToken', 'position', 'purchaseToken', 'idem', 'rid', 'expiresAt', 'result');
    location.reload();
  }

  if (!sale) return <section className="card"><p className="muted">{phase === 'error' ? note : 'Loading…'}</p></section>;

  const now = serverNow();
  const ahead = serving ? Math.max(0, position - serving.serving) : null;
  const etaSec = serving && serving.admitRate > 0 && ahead !== null ? Math.ceil(ahead / serving.admitRate) : null;

  return (
    <section className="card sale">
      <p className="eyebrow">Limited drop · {sale.initialStock.toLocaleString()} pairs · one per customer</p>
      <h1>{sale.name}</h1>
      <p className="price">{rupees(sale.pricePaise)}</p>

      {phase === 'countdown' && (
        now < sale.startsAtMs ? (
          <div className="panel">
            <p className="big mono">{formatIn(sale.startsAtMs - now)}</p>
            <p className="muted">The queue opens at {new Date(sale.startsAtMs).toLocaleTimeString()} (server time).
              Arriving early does not get you ahead; arriving on time does.</p>
            <button className="primary" disabled>Join the queue</button>
          </div>
        ) : (
          <div className="panel">
            <p className="big">The queue is open</p>
            <button className="primary" onClick={() => join()}>Join the queue</button>
          </div>
        )
      )}

      {phase === 'joining' && <div className="panel"><p className="big">Getting you a place in line…</p></div>}

      {phase === 'waiting' && (
        <div className="panel">
          <p className="muted">You're</p>
          <p className="big mono">#{position.toLocaleString()}</p>
          <p className="muted">in line</p>
          {serving && (
            <>
              <div className="progress" role="progressbar" aria-valuemin={0} aria-valuemax={position}
                aria-valuenow={Math.min(position, serving.serving)}>
                <div style={{ width: `${Math.min(100, (serving.serving / Math.max(1, position)) * 100)}%` }} />
              </div>
              <p>{ahead === 0 ? "It's your turn…" : `${ahead!.toLocaleString()} people ahead of you`}
                {etaSec !== null && ahead! > 0 && <> · about {formatIn(etaSec * 1000)}</>}</p>
              <p className="muted">{serving.remaining.toLocaleString()} pairs not yet reserved</p>
              {serving.paused && <p className="warn">Briefly paused. Your place is safe, please keep this page open.</p>}
            </>
          )}
          <p className="muted small">Keep this tab open. Refreshing is safe: you keep your place.</p>
        </div>
      )}

      {(phase === 'turn' || phase === 'reserving') && (
        <div className="panel">
          <p className="big">It's your turn</p>
          <p className="muted">You have about 2 minutes to reserve.</p>
          <button className="primary" disabled={busy} onClick={reserve}>{busy ? 'Reserving…' : 'Reserve now'}</button>
        </div>
      )}

      {(phase === 'holding' || phase === 'paying') && (
        <div className="panel">
          <p className="muted">A pair is held for you</p>
          <p className="big mono">{formatIn(Math.max(0, expiresAt - now))}</p>
          <p className="muted">left to pay. After that it goes back on sale.</p>
          {phase === 'paying'
            ? <p className="big">Confirming your payment…</p>
            : (
              <div className="row">
                <button className="primary" disabled={busy || expiresAt - now <= 0} onClick={() => pay('success')}>
                  Pay {rupees(sale.pricePaise)}
                </button>
                <button className="ghost" disabled={busy} onClick={() => pay('fail')}>Simulate a failed payment</button>
              </div>
            )}
        </div>
      )}

      {phase === 'paid' && (
        <div className="panel good">
          <p className="big">✓ You got them!</p>
          <p>Order confirmed. You were #{position.toLocaleString()} in line.</p>
        </div>
      )}
      {phase === 'soldout' && (
        <div className="panel">
          <p className="big">Sold out, sorry</p>
          <p className="muted">{position ? `You were #${position.toLocaleString()} in line. ` : ''}Every pair has been sold.</p>
        </div>
      )}
      {phase === 'lost' && (
        <div className="panel">
          <p className="big">This one got away</p>
        </div>
      )}

      {note && <p className={phase === 'lost' ? '' : 'warn'} role="status">{note}</p>}
      {['paid', 'soldout', 'lost'].includes(phase) && <button className="link" onClick={startOver}>Start over</button>}
    </section>
  );
}
