// L5: soak. Moderate steady load for DURATION (default 30 min): joins, polls and benchmark
// reserves. Watch Grafana for memory growth, thread growth and connection leaks.
//   k6 run -e DURATION=30m loadtest/l5_soak.js
import http from 'k6/http';
import { check } from 'k6';
import { BASE, admin, as, createSale, testUser } from './lib.js';

const DURATION = __ENV.DURATION || '30m';
export const options = {
  scenarios: {
    joins: { executor: 'constant-arrival-rate', rate: 200, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 200, exec: 'join' },
    polls: { executor: 'constant-arrival-rate', rate: 1000, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 200, exec: 'poll' },
    reserves: { executor: 'constant-arrival-rate', rate: 100, timeUnit: '1s', duration: DURATION, preAllocatedVUs: 100, exec: 'reserve' },
  },
  thresholds: { http_req_failed: ['rate<0.001'], http_req_duration: ['p(99)<300'] },
};

export function setup() {
  const queueSale = createSale({ name: 'L5 queue', stock: 500, startsInSec: -1, durationSec: 4 * 3600 }).id;
  const benchSale = createSale({ name: 'L5 bench', stock: 1_000_000, startsInSec: -1, durationSec: 4 * 3600 }).id;
  admin('POST', `/admin/sales/${benchSale}/strategy`, { strategy: 'REDIS_LUA' });
  return { queueSale, benchSale };
}

export function join({ queueSale }) {
  check(http.post(`${BASE}/api/sales/${queueSale}/queue/join`, '{}', as(testUser(70_000_000))), { join: (r) => r.status === 200 });
}
export function poll({ queueSale }) {
  check(http.get(`${BASE}/api/sales/${queueSale}/queue/serving`), { poll: (r) => r.status === 200 });
}
export function reserve({ benchSale }) {
  check(http.post(`${BASE}/api/bench/sales/${benchSale}/reserve`, null, as(testUser(90_000_000))), { reserve: (r) => r.status === 200 });
}
