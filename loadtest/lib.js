// Shared helpers for QueueX k6 scenarios.
import http from 'k6/http';
import { sleep } from 'k6';

export const BASE = __ENV.BASE || 'http://localhost:8080';
export const ADMIN = { headers: { 'X-Admin-Key': __ENV.ADMIN_KEY || 'dev-admin-key', 'Content-Type': 'application/json' } };
export const JSON_HEADERS = { 'Content-Type': 'application/json' };

// Unique numeric test user per VU and iteration (X-Test-User only works with QUEUEX_TEST_AUTH=true).
export const testUser = (offset = 0) => String(offset + __VU * 1_000_000 + __ITER);
export const as = (user, extra = {}) => ({ headers: { 'X-Test-User': user, 'Content-Type': 'application/json', ...extra } });

export function admin(method, path, body) {
  const res = http.request(method, BASE + path, body === undefined ? null : JSON.stringify(body), ADMIN);
  if (res.status >= 300) throw new Error(`${method} ${path} -> ${res.status} ${res.body}`);
  return res.json();
}

// Test sales end after `durationSec`, so finished runs stop costing background work.
export function createSale({ name = 'k6 drop', stock = 500, holdSeconds = 300, startsInSec = 0, pricePaise = 999900,
                             durationSec = 1800 } = {}) {
  const start = Date.now() + startsInSec * 1000;
  const startsAt = new Date(start).toISOString();
  const endsAt = new Date(start + durationSec * 1000).toISOString();
  return admin('POST', '/admin/sales', { name, pricePaise, initialStock: stock, holdSeconds, startsAt, endsAt });
}

export function waitFor(fn, timeoutSec, label) {
  const until = Date.now() + timeoutSec * 1000;
  while (Date.now() < until) {
    if (fn()) return true;
    sleep(1);
  }
  console.warn(`timed out waiting for ${label}`);
  return false;
}

export const jitter = (min, max) => min + Math.random() * (max - min);

export function writeSummary(name, data, extra = {}) {
  const m = data.metrics;
  const pick = (k, stat) => (m[k] && m[k].values[stat] !== undefined ? m[k].values[stat] : null);
  const out = {
    scenario: name, ...extra,
    requests: pick('http_reqs', 'count'), rps: pick('http_reqs', 'rate'),
    p50_ms: pick('http_req_duration', 'med'), p95_ms: pick('http_req_duration', 'p(95)'),
    p99_ms: pick('http_req_duration', 'p(99)'), failed_rate: pick('http_req_failed', 'rate'),
  };
  return out;
}
