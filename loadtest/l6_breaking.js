// L6: find the breaking point. Keep raising the join rate until p99 or errors break the target,
// then record the highest sustained rate and what broke first (check Grafana at that moment).
//   k6 run -e MAX=20000 loadtest/l6_breaking.js
import http from 'k6/http';
import { check } from 'k6';
import { BASE, as, createSale, testUser, writeSummary } from './lib.js';

const MAX = Number(__ENV.MAX || 20000);
const STEPS = 8;
const stages = [];
for (let i = 1; i <= STEPS; i++) {
  stages.push({ target: Math.round((MAX * i) / STEPS), duration: '5s' });
  stages.push({ target: Math.round((MAX * i) / STEPS), duration: '15s' });
}

export const options = {
  scenarios: {
    ramp: { executor: 'ramping-arrival-rate', startRate: 100, timeUnit: '1s', preAllocatedVUs: 2000,
            maxVUs: Number(__ENV.MAX_VUS || 30000), stages },
  },
  thresholds: {
    'http_req_duration{name:join}': [{ threshold: 'p(99)<200', abortOnFail: true, delayAbortEval: '10s' }],
    'http_req_failed{name:join}': [{ threshold: 'rate<0.01', abortOnFail: true, delayAbortEval: '10s' }],
  },
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
};

export function setup() {
  return { saleId: createSale({ name: 'L6 breaking point', stock: 500, startsInSec: -1 }).id };
}

export default function ({ saleId }) {
  const r = http.post(`${BASE}/api/sales/${saleId}/queue/join`, '{}', { ...as(testUser(30_000_000)), tags: { name: 'join' } });
  check(r, { joined: (x) => x.status === 200 });
}

export function handleSummary(data) {
  const out = writeSummary('L6', data, { max_target: MAX });
  return { 'loadtest/results/l6.json': JSON.stringify(out, null, 2), stdout: JSON.stringify(out) + '\n' };
}
