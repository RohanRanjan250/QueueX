// L2: the 12:00:00 spike. Arrival rate ramps from 0 to PEAK joins/s in 10 s, holds for 20 s.
//   k6 run -e PEAK=5000 loadtest/l2_spike.js
import http from 'k6/http';
import { check } from 'k6';
import { BASE, as, createSale, testUser, writeSummary } from './lib.js';

const PEAK = Number(__ENV.PEAK || 5000);

export const options = {
  scenarios: {
    spike: {
      executor: 'ramping-arrival-rate', startRate: 0, timeUnit: '1s',
      preAllocatedVUs: Math.min(PEAK, 5000), maxVUs: Number(__ENV.MAX_VUS || 20000),
      stages: [
        { target: PEAK, duration: '10s' }, // the rush at 12:00:00
        { target: PEAK, duration: '20s' },
        { target: 0, duration: '10s' },
      ],
    },
  },
  thresholds: {
    'http_req_duration{name:join}': ['p(99)<200'],
    'http_req_failed{name:join}': ['rate<0.001'],
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { saleId: createSale({ name: 'L2 spike', stock: 500, startsInSec: -1 }).id };
}

export default function ({ saleId }) {
  const res = http.post(`${BASE}/api/sales/${saleId}/queue/join`, '{}',
    { ...as(testUser(10_000_000)), tags: { name: 'join' }, responseCallback: http.expectedStatuses(200, 429) });
  check(res, { 'joined or shed': (r) => r.status === 200 || r.status === 429 });
}

export function handleSummary(data) {
  const out = writeSummary('L2', data, { peak_target: PEAK });
  return { 'loadtest/results/l2.json': JSON.stringify(out, null, 2), stdout: JSON.stringify(out) + '\n' };
}
