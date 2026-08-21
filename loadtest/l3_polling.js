// L3: polling storm. VUS clients poll the shared "now serving" number every 2-4 s (jittered).
// Proves the edge cache works: Java should see about 1 request per second, not thousands.
//   k6 run -e VUS=20000 loadtest/l3_polling.js
import http from 'k6/http';
import { check, sleep } from 'k6';
import { BASE, admin, createSale, jitter, writeSummary } from './lib.js';

const VUS = Number(__ENV.VUS || 20000);
const DURATION = __ENV.DURATION || '60s';

export const options = {
  scenarios: { pollers: { executor: 'constant-vus', vus: VUS, duration: DURATION } },
  thresholds: { 'http_req_duration{name:serving}': ['p(99)<50'], 'http_req_failed{name:serving}': ['rate<0.001'] },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  const sale = createSale({ name: 'L3 polling', stock: 500, startsInSec: -1 });
  return { saleId: sale.id, hitsBefore: 0, start: Date.now() };
}

export default function ({ saleId }) {
  sleep(jitter(0, 3)); // spread the first poll too
  const res = http.get(`${BASE}/api/sales/${saleId}/queue/serving`, { tags: { name: 'serving' } });
  check(res, { ok: (r) => r.status === 200 });
  sleep(jitter(2, 4));
}

export function teardown({ saleId, start }) {
  const s = admin('GET', `/admin/sales/${saleId}/stats`);
  const secs = (Date.now() - start) / 1000;
  console.log(`L3: requests that reached Java = ${s.serving_hits} over ${secs.toFixed(0)} s ` +
    `(${(s.serving_hits / secs).toFixed(2)}/s)`);
  return { javaHits: s.serving_hits, secs };
}

export function handleSummary(data) {
  const out = writeSummary('L3', data, { vus: VUS });
  return { 'loadtest/results/l3.json': JSON.stringify(out, null, 2), stdout: JSON.stringify(out) + '\n' };
}
