// QueueX mock payment gateway: behaves like a real gateway, but badly on purpose.
// No dependencies. All state is in memory.
//
// API (Bearer API_KEY on all but /pay and /health):
//   POST /v1/payments                {amount, currency, reference}   Idempotency-Key required
//   GET  /v1/payments/:id
//   POST /v1/payments/:id/pay        {outcome?: "success" | "fail"}  the customer pays (public)
//   POST /v1/payments/:id/refund     Idempotency-Key required
//   GET|POST /v1/chaos               read or change the chaos settings
//   GET  /health
//
// Webhooks: POST WEBHOOK_URL with X-Gateway-Timestamp and
//   X-Gateway-Signature = hex(HMAC-SHA256(WEBHOOK_SECRET, timestamp + "." + body)).
// Retried with backoff until a 2xx, like real gateways.

'use strict';
const http = require('http');
const crypto = require('crypto');

const PORT = Number(process.env.PORT || 9090);
const API_KEY = process.env.GATEWAY_API_KEY || 'dev-gateway-key';
const WEBHOOK_URL = process.env.WEBHOOK_URL || 'http://localhost:8080/api/webhooks/payments';
const WEBHOOK_SECRET = process.env.WEBHOOK_SECRET || 'dev-webhook-secret-change-me-0123456789';

const num = (name, dflt) => (process.env[name] !== undefined ? Number(process.env[name]) : dflt);
const chaos = {
  latency_p50_ms: num('CHAOS_LATENCY_P50_MS', 300),   // time from "pay" to capture
  latency_p99_ms: num('CHAOS_LATENCY_P99_MS', 1500),
  failure_rate: num('CHAOS_FAILURE_RATE', 0),          // payments that fail
  duplicate_rate: num('CHAOS_DUPLICATE_RATE', 0),      // webhooks sent 2-3 times
  late_rate: num('CHAOS_LATE_RATE', 0),                // webhooks delayed by late_ms
  late_ms: num('CHAOS_LATE_MS', 360000),
  out_of_order_rate: num('CHAOS_OUT_OF_ORDER_RATE', 0),// stale capture replayed after a refund
  bad_signature_rate: num('CHAOS_BAD_SIGNATURE_RATE', 0), // extra forged copy with a bad HMAC
};

const payments = new Map();   // id -> payment
const idempotency = new Map(); // "create:<key>" -> id, "refund:<key>" -> id
const stats = { created: 0, captured: 0, failed: 0, refunded: 0, webhooks_sent: 0, webhook_attempts: 0 };

const rid = (p) => p + '_' + crypto.randomBytes(8).toString('hex');
const chance = (p) => Math.random() < p;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function latency() {
  if (chaos.latency_p50_ms <= 0) return 0;
  if (chance(0.01)) return chaos.latency_p99_ms * (1 + Math.random() * 0.3);
  return chaos.latency_p50_ms * (0.5 + Math.random());
}

function view(p) {
  return {
    id: p.id, amount: p.amount, currency: p.currency, reference: p.reference, status: p.status,
    created_at: p.created_at, captured_at: p.captured_at || null, refunded_at: p.refunded_at || null,
  };
}

// ---------------------------------------------------------------- webhooks

function sign(ts, body) {
  return crypto.createHmac('sha256', WEBHOOK_SECRET).update(ts + '.' + body).digest('hex');
}

async function post(body, signature, ts) {
  const url = new URL(WEBHOOK_URL);
  return new Promise((resolve) => {
    const req = http.request({
      hostname: url.hostname, port: url.port || 80, path: url.pathname, method: 'POST', timeout: 5000,
      headers: {
        'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(body),
        'X-Gateway-Timestamp': ts, 'X-Gateway-Signature': signature,
      },
    }, (res) => { res.resume(); resolve(res.statusCode); });
    req.on('timeout', () => req.destroy());
    req.on('error', () => resolve(0));
    req.end(body);
  });
}

async function deliver(event, delayMs) {
  if (delayMs > 0) await sleep(delayMs);
  const body = JSON.stringify(event);
  for (let attempt = 0; attempt < 10; attempt++) {
    const ts = String(Math.floor(Date.now() / 1000)); // re-signed per attempt, like real gateways
    stats.webhook_attempts++;
    const status = await post(body, sign(ts, body), ts);
    if (status >= 200 && status < 300) { stats.webhooks_sent++; return; }
    await sleep(Math.min(30000, 500 * 2 ** attempt));
  }
  console.error(`webhook ${event.event_id} (${event.type}) gave up after 10 attempts`);
}

function emit(type, p) {
  const event = {
    event_id: rid('evt'), type, payment_id: p.id, reference: p.reference, amount: p.amount,
    captured_at: p.captured_at || null, created: Date.now(),
  };
  const delay = chance(chaos.late_rate) ? chaos.late_ms : 0;
  deliver(event, delay);
  if (chance(chaos.duplicate_rate)) {
    const copies = 1 + Math.floor(Math.random() * 2);
    for (let i = 0; i < copies; i++) deliver(event, delay + 50 + Math.random() * 1500);
  }
  if (chance(chaos.bad_signature_rate)) {
    const body = JSON.stringify(event);
    post(body, 'deadbeef' + sign('0', body).slice(8), String(Math.floor(Date.now() / 1000)));
  }
  return event;
}

// ---------------------------------------------------------------- handlers

async function pay(p, outcome) {
  if (p.status !== 'created' && p.status !== 'failed') return; // already paid or in flight
  p.status = 'processing';
  await sleep(latency());
  const fail = outcome === 'fail' || (outcome !== 'success' && chance(chaos.failure_rate));
  if (fail) {
    p.status = 'failed';
    stats.failed++;
    emit('payment.failed', p);
    return;
  }
  p.status = 'captured';
  p.captured_at = Date.now();
  stats.captured++;
  emit('payment.captured', p);
}

function refund(p) {
  if (p.status === 'refunded') return true;
  if (p.status !== 'captured') return false;
  p.status = 'refunded';
  p.refunded_at = Date.now();
  stats.refunded++;
  emit('refund.processed', p);
  if (chance(chaos.out_of_order_rate)) {
    // a stale capture event arriving after the refund: receivers must not undo the refund
    setTimeout(() => deliver({
      event_id: rid('evt'), type: 'payment.captured', payment_id: p.id, reference: p.reference,
      amount: p.amount, captured_at: p.captured_at, created: Date.now(),
    }, 0), 500);
  }
  return true;
}

function send(res, status, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(body);
}

function authorized(req) {
  const h = req.headers.authorization || '';
  const given = Buffer.from(h.replace(/^Bearer\s+/i, ''));
  const want = Buffer.from(API_KEY);
  return given.length === want.length && crypto.timingSafeEqual(given, want);
}

async function readJson(req) {
  let raw = '';
  for await (const chunk of req) {
    raw += chunk;
    if (raw.length > 1e5) throw new Error('body too large');
  }
  return raw ? JSON.parse(raw) : {};
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url, 'http://x');
    const path = url.pathname.replace(/^\/gateway/, ''); // also works behind the /gateway/ proxy prefix
    const m = path.match(/^\/v1\/payments\/([\w-]+)(\/pay|\/refund)?$/);

    if (path === '/health') return send(res, 200, { ok: true, stats, payments: payments.size });

    if (req.method === 'POST' && m && m[2] === '/pay') {
      const p = payments.get(m[1]);
      if (!p) return send(res, 404, { error: 'NOT_FOUND' });
      const body = await readJson(req);
      pay(p, body.outcome);
      return send(res, 202, view(p));
    }

    if (!authorized(req)) return send(res, 401, { error: 'UNAUTHORIZED' });

    if (path === '/v1/chaos') {
      if (req.method === 'POST') {
        const body = await readJson(req);
        for (const k of Object.keys(chaos)) if (body[k] !== undefined) chaos[k] = Number(body[k]);
      }
      return send(res, 200, chaos);
    }

    if (req.method === 'POST' && path === '/v1/payments') {
      const key = req.headers['idempotency-key'];
      if (!key) return send(res, 400, { error: 'IDEMPOTENCY_KEY_REQUIRED' });
      const existing = idempotency.get('create:' + key);
      if (existing) return send(res, 200, view(payments.get(existing)));
      const body = await readJson(req);
      if (!Number.isInteger(body.amount) || body.amount <= 0) return send(res, 400, { error: 'BAD_AMOUNT' });
      const p = {
        id: rid('pay'), amount: body.amount, currency: body.currency || 'INR',
        reference: String(body.reference || ''), status: 'created', created_at: Date.now(),
      };
      payments.set(p.id, p);
      idempotency.set('create:' + key, p.id);
      stats.created++;
      await sleep(Math.min(200, latency() / 4));
      return send(res, 200, view(p));
    }

    if (req.method === 'GET' && m && !m[2]) {
      const p = payments.get(m[1]);
      return p ? send(res, 200, view(p)) : send(res, 404, { error: 'NOT_FOUND' });
    }

    if (req.method === 'POST' && m && m[2] === '/refund') {
      const p = payments.get(m[1]);
      if (!p) return send(res, 404, { error: 'NOT_FOUND' });
      const key = req.headers['idempotency-key'];
      if (key) idempotency.set('refund:' + key, p.id);
      return refund(p) ? send(res, 200, view(p)) : send(res, 409, { error: 'NOT_CAPTURED', status: p.status });
    }

    return send(res, 404, { error: 'NOT_FOUND' });
  } catch (e) {
    return send(res, 400, { error: 'BAD_REQUEST', message: String(e.message || e) });
  }
});

server.keepAliveTimeout = 65000;
server.listen(PORT, () => console.log(`mock gateway on :${PORT}, webhooks -> ${WEBHOOK_URL}`, chaos));
