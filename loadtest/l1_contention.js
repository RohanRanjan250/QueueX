// L1: correctness under contention. N buyers hit the reserve path directly (no queue) for one
// strategy. Every strategy but NAIVE must sell exactly the stock.
//   k6 run -e STRATEGY=CONDITIONAL loadtest/l1_contention.js
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import { BASE, admin, as, createSale, testUser, writeSummary } from './lib.js';

const STRATEGY = (__ENV.STRATEGY || 'REDIS_LUA').toUpperCase();
const BUYERS = Number(__ENV.BUYERS || 5000);
const UNITS = Number(__ENV.UNITS || 500);
const won = new Counter('reservations_won');
const reserveTime = new Trend('reserve_ms', true);
const retries = new Counter('strategy_retries');
// Server-side truth, filled in by teardown: rows in bench_claims (SQL) or units gone from Redis (Lua).
const serverSold = new Counter('server_sold');

export const options = {
  scenarios: {
    buyers: { executor: 'shared-iterations', vus: Math.min(BUYERS, Number(__ENV.VUS || 100)), iterations: BUYERS, maxDuration: '5m' },
  },
  thresholds: { 'http_req_failed{name:reserve}': ['rate<0.001'] },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const sale = createSale({ name: `L1 ${STRATEGY}`, stock: UNITS, startsInSec: -1 });
  admin('POST', `/admin/sales/${sale.id}/strategy`, { strategy: STRATEGY });
  admin('POST', `/admin/sales/${sale.id}/bench/reset`);
  return { saleId: sale.id };
}

export default function ({ saleId }) {
  const res = http.post(`${BASE}/api/bench/sales/${saleId}/reserve`, null,
    { ...as(testUser()), tags: { name: 'reserve' }, responseCallback: http.expectedStatuses(200, 410) });
  reserveTime.add(res.timings.duration);
  if (res.status === 200) won.add(1);
  check(res, { 'won or sold out': (r) => r.status === 200 || r.status === 410 });
}

export function teardown({ saleId }) {
  const r = admin('GET', `/admin/sales/${saleId}/bench`);
  retries.add(r.retries);
  const sold = r.dbClaims !== undefined ? r.dbClaims : r.initialStock - r.redisStockLeft;
  serverSold.add(sold);
  console.log(`L1 ${STRATEGY}: sold=${sold} successes=${r.successes} oversold=${Math.max(0, sold - r.initialStock)} retries=${r.retries}`);
  if (STRATEGY !== 'NAIVE' && sold > r.initialStock) throw new Error(`${STRATEGY} OVERSOLD by ${sold - r.initialStock}`);
  return r;
}

export function handleSummary(data) {
  const m = data.metrics;
  const out = writeSummary('L1', data, {
    strategy: STRATEGY, buyers: BUYERS, units: UNITS,
    won_client: m.reservations_won ? m.reservations_won.values.count : 0,
    won: m.server_sold ? m.server_sold.values.count : null,
    reserve_rps: m.http_reqs.values.rate,
    retries: m.strategy_retries ? m.strategy_retries.values.count : 0,
  });
  out.oversold = out.won === null ? null : Math.max(0, out.won - UNITS);
  out.reserve_p50_ms = m.reserve_ms ? m.reserve_ms.values.med : null;
  out.reserve_p99_ms = m.reserve_ms ? m.reserve_ms.values['p(99)'] : null;
  return { [`loadtest/results/l1_${STRATEGY}.json`]: JSON.stringify(out, null, 2), stdout: JSON.stringify(out) + '\n' };
}
