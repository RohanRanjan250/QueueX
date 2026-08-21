// L4: the full journey under payment chaos. Each buyer joins, waits its turn, reserves, checks
// out and pays; the gateway duplicates, delays, fails and forges webhooks. At the end every
// invariant (I1-I5) must hold.
//   k6 run -e BUYERS=3000 -e UNITS=300 loadtest/l4_journey.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';
import { BASE, admin, as, createSale, jitter, testUser, waitFor, writeSummary } from './lib.js';

const BUYERS = Number(__ENV.BUYERS || 3000);
const UNITS = Number(__ENV.UNITS || 300);
const CHAOS = (__ENV.CHAOS || 'on') === 'on';
const paid = new Counter('journeys_paid');
const soldOut = new Counter('journeys_sold_out');
const lost = new Counter('journeys_lost');

export const options = {
  scenarios: {
    buyers: { executor: 'per-vu-iterations', vus: BUYERS, iterations: 1, maxDuration: __ENV.MAX_DURATION || '6m' },
  },
  thresholds: { checks: ['rate>0.99'] },
  setupTimeout: '60s',
  teardownTimeout: '5m',
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  admin('POST', '/admin/chaos/gateway', CHAOS
    ? { duplicate_rate: 0.3, late_rate: 0.05, late_ms: 20000, failure_rate: 0.1, out_of_order_rate: 0.2,
        bad_signature_rate: 0.01, latency_p50_ms: 800, latency_p99_ms: 4000 }
    : { duplicate_rate: 0, late_rate: 0, failure_rate: 0, out_of_order_rate: 0, bad_signature_rate: 0 });
  const sale = createSale({ name: 'L4 journey', stock: UNITS, holdSeconds: 30, startsInSec: 2 });
  sleep(2);
  return { saleId: sale.id };
}

function post(path, body, user, headers = {}, retries = 6) {
  for (let i = 0; ; i++) {
    const r = http.post(BASE + path, body === null ? null : JSON.stringify(body), as(user, headers));
    if ((r.status === 429 || r.status === 503 || r.status === 502 || r.status === 0) && i < retries) {
      sleep(Number(r.headers['Retry-After'] || 1) + Math.random());
      continue;
    }
    return r;
  }
}

export default function ({ saleId }) {
  const user = testUser(50_000_000);
  const base = `/api/sales/${saleId}`;
  sleep(jitter(0, 5)); // arrivals spread over ~5 s

  const join = post(`${base}/queue/join`, {}, user);
  if (!check(join, { joined: (r) => r.status === 200 || r.status === 410 })) return;
  if (join.status === 410) { soldOut.add(1); return; }
  const { position, queueToken } = join.json();

  // wait for our turn on the shared, cached number
  for (;;) {
    const s = http.get(BASE + `${base}/queue/serving`, { tags: { name: 'serving' } });
    if (s.status === 200) {
      const v = s.json();
      if (v.soldOut) { soldOut.add(1); return; }
      if (position <= v.serving) break;
    }
    sleep(jitter(2, 4));
  }
  const admit = post(`${base}/queue/admit`, { queueToken }, user);
  if (admit.status === 410) { soldOut.add(1); return; }
  if (!check(admit, { admitted: (r) => r.status === 200 })) return;

  const key = 'k6-' + user;
  const res = post(`${base}/reserve`, null, user, { 'X-Purchase-Token': admit.json('purchaseToken'), 'Idempotency-Key': key });
  if (res.status === 410) { soldOut.add(1); return; }
  if (!check(res, { reserved: (r) => r.status === 200 })) return;
  const rid = res.json('reservationId');

  // pay; on a failed payment try again while the hold lasts
  for (let attempt = 0; attempt < 3; attempt++) {
    const c = post(`${base}/reservations/${rid}/checkout`, null, user);
    if (c.status !== 200) break;
    post(c.json('payUrl'), {}, user);
    for (let i = 0; i < 40; i++) {
      sleep(1.5);
      const st = http.get(BASE + `${base}/reservations/${rid}`, as(user));
      if (st.status !== 200) continue;
      const v = st.json();
      if (v.status === 'PAID') { paid.add(1); return; }
      if (v.status === 'EXPIRED' || v.status === 'VOID' || (v.refunds && v.refunds.length)) { lost.add(1); return; }
      if (v.paymentStatus === 'FAILED') break;
    }
  }
  lost.add(1);
}

export function teardown({ saleId }) {
  admin('POST', '/admin/chaos/gateway', { duplicate_rate: 0, late_rate: 0, failure_rate: 0, out_of_order_rate: 0, bad_signature_rate: 0 });
  // let holds expire, late webhooks land, refunds complete and the stream drain
  waitFor(() => {
    const s = admin('GET', `/admin/sales/${saleId}/stats`);
    return s.holds === 0 && s.orderStreamLag === 0 && s.queueStreamLag === 0;
  }, 150, 'holds to settle');
  waitFor(() => {
    const r = admin('GET', `/admin/sales/${saleId}/report`);
    return !r.payments.REFUND_PENDING;
  }, 60, 'refunds to complete');
  const report = admin('GET', `/admin/sales/${saleId}/report`);
  const inv = report.invariants;
  console.log('L4 report: ' + JSON.stringify({ orders: report.orders, payments: report.payments,
    refundReasons: report.refundReasons, queue: report.queue, timeToSellOutMs: report.timeToSellOutMs }));
  inv.checks.forEach((c) => console.log(`  ${c.ok ? 'OK  ' : 'FAIL'} ${c.invariant} ${c.name}: ${c.detail}`));
  if (inv.violations !== 0) throw new Error(`L4: ${inv.violations} invariant violations`);
  const sold = report.orders.PAID || 0;
  if (sold > UNITS) throw new Error(`L4: OVERSOLD ${sold} > ${UNITS}`);
  return report;
}

export function handleSummary(data) {
  const m = data.metrics;
  const out = writeSummary('L4', data, {
    buyers: BUYERS, units: UNITS, chaos: CHAOS,
    paid: m.journeys_paid ? m.journeys_paid.values.count : 0,
    sold_out: m.journeys_sold_out ? m.journeys_sold_out.values.count : 0,
    lost: m.journeys_lost ? m.journeys_lost.values.count : 0,
  });
  return { 'loadtest/results/l4.json': JSON.stringify(out, null, 2), stdout: JSON.stringify(out) + '\n' };
}
