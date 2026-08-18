// Fetch wrapper: session auth, server-clock sync, and polite retries that honour Retry-After.

export class ApiError extends Error {
  constructor(public status: number, public code: string, message: string,
              public body: Record<string, unknown> = {}, public retryAfter = 0) {
    super(message);
  }
}

const SESSION_KEY = 'qx.session';
export const session = {
  get token() { return localStorage.getItem(SESSION_KEY); },
  get user(): { userId: number; username: string } | null {
    const raw = localStorage.getItem(SESSION_KEY + '.user');
    return raw ? JSON.parse(raw) : null;
  },
  set(token: string, user: { userId: number; username: string }) {
    localStorage.setItem(SESSION_KEY, token);
    localStorage.setItem(SESSION_KEY + '.user', JSON.stringify(user));
  },
  clear() {
    localStorage.removeItem(SESSION_KEY);
    localStorage.removeItem(SESSION_KEY + '.user');
  },
};

export const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
export const jitter = (min: number, max: number) => min + Math.random() * (max - min);

type Opts = { method?: string; body?: unknown; headers?: Record<string, string>; retries?: number; admin?: boolean };

export async function api<T = any>(path: string, opts: Opts = {}): Promise<T> {
  const { method = 'GET', body, headers = {}, retries = 0, admin = false } = opts;
  for (let attempt = 0; ; attempt++) {
    const h: Record<string, string> = { ...headers };
    if (body !== undefined) h['Content-Type'] = 'application/json';
    if (session.token && !admin) h['Authorization'] = 'Bearer ' + session.token;
    if (admin) h['X-Admin-Key'] = localStorage.getItem('qx.adminKey') || '';
    let res: Response | null = null;
    try {
      res = await fetch(path, { method, headers: h, body: body === undefined ? undefined : JSON.stringify(body) });
    } catch {
      res = null; // network blip
    }
    if (res && res.ok) {
      const text = await res.text();
      return (text ? JSON.parse(text) : {}) as T;
    }
    let parsed: Record<string, any> = {};
    if (res) {
      try { parsed = await res.json(); } catch { /* not json */ }
    }
    const status = res ? res.status : 0;
    const retryAfter = Number(res?.headers.get('Retry-After') || parsed.retryAfter || 0);
    const retryable = status === 0 || status === 429 || status === 502 || status === 503 || status === 504;
    if (retryable && attempt < retries) {
      // back off, with jitter so a crowd of clients does not retry in lockstep
      const base = retryAfter > 0 ? retryAfter * 1000 : Math.min(8000, 500 * 2 ** attempt);
      await sleep(base + jitter(0, 1000));
      continue;
    }
    throw new ApiError(status, parsed.error || (status ? 'HTTP_' + status : 'NETWORK'),
      parsed.message || 'Request failed', parsed, retryAfter);
  }
}

// ---- server clock: NTP-style offset, keep the sample with the smallest round trip
let offset = 0;
export const serverNow = () => Date.now() + offset;

export async function syncClock(samples = 5) {
  let best = { rtt: Infinity, offset: 0 };
  for (let i = 0; i < samples; i++) {
    try {
      const t0 = Date.now();
      const { serverTimeMs } = await api<{ serverTimeMs: number }>('/api/time');
      const t1 = Date.now();
      if (t1 - t0 < best.rtt) best = { rtt: t1 - t0, offset: serverTimeMs - (t0 + t1) / 2 };
    } catch { /* keep the best so far */ }
  }
  if (best.rtt !== Infinity) offset = best.offset;
  return offset;
}

export const uuid = () =>
  (crypto.randomUUID ? crypto.randomUUID() : Array.from(crypto.getRandomValues(new Uint8Array(16)),
    (b) => b.toString(16).padStart(2, '0')).join(''));

export const rupees = (paise: number) =>
  '₹' + (paise / 100).toLocaleString('en-IN', { maximumFractionDigits: 2 });
