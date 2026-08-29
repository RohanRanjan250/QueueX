# QueueX design

500 limited-edition sneakers go on sale at exactly 12:00:00 and 100,000 people press "Buy" in the
same second. QueueX sells exactly 500. It never sells 501, never keeps money for a pair it did not
deliver, admits buyers in the order they joined, and keeps serving through instance crashes, Redis
restarts, a slow database and a misbehaving payment gateway.

This document describes the system as built. Each section states the rule, then how the code
enforces it, then the failure cases the first draft missed and how they are now closed (marked
**Hardening**).

---

## Contents

1. [Invariants](#1-invariants)
2. [Architecture](#2-architecture)
3. [Never oversell: six strategies](#3-never-oversell-six-strategies)
4. [Data model](#4-data-model)
5. [Waiting room](#5-waiting-room)
6. [Reservations, payment and expiry](#6-reservations-payment-and-expiry)
7. [Redis to Postgres: the fenced stream writer](#7-redis-to-postgres-the-fenced-stream-writer)
8. [Redis loss and recovery](#8-redis-loss-and-recovery)
9. [Reconciliation](#9-reconciliation)
10. [Edge, load shedding and bots](#10-edge-load-shedding-and-bots)
11. [API](#11-api)
12. [Frontend](#12-frontend)
13. [Mock payment gateway](#13-mock-payment-gateway)
14. [Testing, load and chaos](#14-testing-load-and-chaos)
15. [Observability](#15-observability)
16. [Running in production](#16-running-in-production)
17. [Known limits](#17-known-limits)

---

## 1. Invariants

| # | Invariant | Enforced by | Checked by |
|---|---|---|---|
| I1 | **No oversell:** held + paid ≤ capacity, always | `reserve.lua` (atomic), and `sale_ledger` `CHECK (live <= capacity)` in Postgres as a second, independent wall | Reconciler every 10 s, end-of-test assertion |
| I2 | **No double charge:** at most one kept capture per reservation | `payment_intents.reservation_id UNIQUE`, `payments.gateway_payment_id UNIQUE`, any extra capture is refunded | Reconciler |
| I3 | **One per customer:** one live (HELD or PAID) order per user per sale | `buyers` hash in Redis, partial unique index `one_live_order_per_user` in Postgres | Reconciler |
| I4 | **No lost money:** every capture ends as a PAID order or a refund | Refund outbox (`REFUND_PENDING` → `REFUNDED`), sweeper asks the gateway before expiring | Reconciler (and it heals captures that arrived during a Redis outage) |
| I5 | **Fairness:** admitted in join order | One atomic `INCR` for positions, one monotonic `serving` counter, signed tokens | Fairness audit in the post-sale report |

`queuex_invariant_violations` is exported per sale and must stay at 0. It sits in the middle of
both dashboards.

---

## 2. Architecture

```
                 browsers (React app, served by the edge)
                        │
                        ▼
              ┌───────────────────┐  limit_req per IP and per token, 429 + Retry-After
              │  Nginx (edge)     │  1 s micro-cache of GET /queue/serving (cache lock on)
              └───┬──────────┬────┘
                  ▼          ▼
            ┌──────────┐ ┌──────────┐    Spring Boot 3.3, Java 21 virtual threads.
            │  app1    │ │  app2    │    Every instance serves every endpoint. Background
            └──┬────┬──┘ └──┬────┬──┘    jobs that must run once use a Redis leader lease.
               │    │       │    │
               ▼    │       ▼    │ HMAC-signed webhooks (via the edge)
        ┌──────────────────┐     │       ┌──────────────────────┐
        │     Redis 7      │     └──────▶│ Mock payment gateway │ latency, failures,
        │ stock, holds,    │◀────────────│  (Node, no deps)     │ duplicate, late,
        │ queue, streams   │             └──────────────────────┘ out-of-order webhooks
        └────────┬─────────┘
                 │ XREADGROUP, one fenced writer per stream
                 ▼
        ┌──────────────────┐   ┌───────────────┐
        │  PostgreSQL 16   │◀──│ Toxiproxy     │ adds latency to the DB on demand
        │  orders, money   │   └───────────────┘
        └──────────────────┘
   Prometheus + Grafana scrape both instances.   k6 scripts drive load.
```

Why it is split this way:

- **The hot path (join, reserve) touches only Redis.** Each step is one Lua script, and Redis runs
  one script at a time, so nothing interleaves between a check and its write.
- **Postgres holds the durable truth for orders and money.** A writer copies the Redis event stream
  into Postgres in batches. Postgres is not hit 100,000 times at 12:00:00.
- **The queue status endpoint returns one global number**, so the edge can cache it. 100,000 clients
  polling cause about one request per second to Java.

### Stack

| Layer | Choice |
|---|---|
| Backend | Java 21, Spring Boot 3.3 (MVC on virtual threads), JdbcTemplate, Flyway |
| Hot data | Redis 7: Lua, Streams with consumer groups, sorted sets. AOF `everysec`, `noeviction` |
| Durable data | PostgreSQL 16 |
| Edge | Nginx (rate limits, micro-cache, static files) |
| Frontend | React 18, Vite, TypeScript, plain SVG charts |
| Load and chaos | k6, Toxiproxy, a chaos API in the app (off by default) |
| Monitoring | Micrometer → Prometheus → Grafana |
| Tests | JUnit 5 + Testcontainers (real Postgres and Redis) |

### One clock

**Hardening.** The first draft passed `nowMs` from the JVM into scripts. Two instances whose clocks
differ by 300 ms would then disagree about whether a hold had expired or a sale had started. Every
script now reads `redis.call('TIME')`, and Java reads time through `RedisOps.nowMs()`. Redis is the
only clock that decides anything. `/api/time` returns Redis time, so the countdown in the browser is
synced to the same source.

---

## 3. Never oversell: six strategies

All six sit behind one interface and can be switched per sale (`POST /admin/sales/{id}/strategy`)
for benchmarking. Production always uses E.

```java
public interface InventoryStrategy {
    Result reserve(long saleId, long userId, UUID reservationId);
}
```

| | Strategy | How | Correct? |
|---|---|---|---|
| A | Naive read-then-write | `SELECT remaining`, then `UPDATE remaining = ?`. A configurable sleep between the two (`queuex.bench.naive-race-window-micros`) widens the window so the race shows up reliably | **No, on purpose.** The benchmark shows oversell climbing |
| B | `SELECT ... FOR UPDATE` | Row lock, then decrement | Yes, but every buyer queues on one row |
| C | Conditional update | `UPDATE ... SET remaining = remaining - 1 WHERE remaining > 0 RETURNING` | Yes. Best pure-SQL answer |
| D | Optimistic (version column) | `WHERE version = ?`, retry with a cap | Yes, but contention turns into a retry storm (retries are counted) |
| E | Redis + Lua | `reserve.lua` | Yes. Production path |
| F | Sharded rows | 10 rows, random start shard, strategy C on each, move on when empty | Yes. Spreads row contention; "sold out" needs every shard checked |

Strategies A-D and F write a `bench_claims` row per success, so oversell is counted from real rows
and not from a counter that could be wrong in the same way. `StrategyConcurrencyTest` runs every
strategy against real Postgres with concurrent buyers. It asserts that A oversells and B-F never do.

`loadtest/bench_all.sh` runs the same k6 script (`l1_contention.js`) against each strategy and
prints a Markdown table: reservations/s, p50, p99, oversold, retries.

### `reserve.lua`

Keys share the hash tag `{s:<id>}`, so in Redis Cluster all of one sale's keys sit on one node and a
script may touch them all.

In one atomic step the script:

1. **Replays an idempotent retry.** If `idem:{s}:<user>:<key>` exists, it returns the stored
   reservation (code 3, REPLAY).
2. Refuses if the sale is paused for recovery (-4), not initialised (-3), or ended (-6).
3. Refuses if the user already has a live reservation (2, ALREADY_HAVE_ONE).
4. Refuses if stock is 0 (-1, SOLD_OUT).
5. Consumes the user's purchase token from `q:admitted`, decrements stock, writes the reservation
   hash, the `buyers` entry, the `holds` entry and the idempotency record, and appends a `RESERVED`
   event to `events:{s}`.

Stock, reservation, idempotency record and the event for Postgres change together or not at all.

**Hardening.**

- **Idempotency inside the script.** The draft used `SET idem NX "IN_PROGRESS"` before the reserve
  and a second `SET` after it. If an instance died between the two, the key stayed IN_PROGRESS for
  10 minutes and the user was locked out of a reservation they actually held. Now the idempotency
  record is written inside the same script as the reservation, so it can never disagree with it.
- **Missing state means NOT_READY, not SOLD_OUT.** The draft did `GET stock or '0'`, so a wiped
  Redis made every buyer see "sold out" while hundreds of pairs were still unsold. A missing stock
  key now returns NOT_READY, and recovery is triggered.
- **The expiry is computed in Redis** from `TIME` plus the sale's hold seconds, not taken from the
  caller.

---

## 4. Data model

### Postgres (`V1__init.sql`)

| Table | Purpose | Notable constraints |
|---|---|---|
| `users` | Accounts (PBKDF2-SHA256, 120k iterations) | unique email |
| `sales` | Sale config: stock, start, end, price, hold seconds, per-user limit, strategy. A sale created without an end gets 24 h: every background job loops over live sales, so an open-ended sale would cost work forever | `per_user_limit = 1`, `ends_at > starts_at` |
| `sale_ledger` | `capacity`, `live` per sale | **`CHECK (live <= capacity)`**: the oversell backstop |
| `inventory`, `inventory_shards`, `bench_claims` | Benchmark strategies A-F | `remaining >= 0` |
| `orders` | One row per reservation: HELD → PAID / EXPIRED / VOID | PK `reservation_id`; partial unique `(sale_id, user_id) WHERE status IN ('HELD','PAID')` |
| `payment_intents` | One gateway payment per reservation | `reservation_id UNIQUE` |
| `payments` | Captures: CAPTURED → REFUND_PENDING → REFUNDED | `gateway_payment_id UNIQUE`, `refund_attempts` |
| `webhook_events` | Processed gateway event ids | PK `event_id` |
| `writer_fence` | Fence token per stream | |
| `queue_entries`, `admissions` | Durable copy of positions and admissions, for the fairness audit and recovery | |
| `stream_dead_letters` | Stream entries that failed repeatedly | |

**Hardening: the ledger backstop.** Redis is fast but not the final authority. When the writer
copies a `RESERVED` event, it increments `sale_ledger.live` in the same transaction. If that would
exceed capacity (say, after a recovery bug), the CHECK fails. The writer then marks that order VOID,
runs `transition.lua VOID` in Redis, and refunds any payment. Postgres cannot record an oversell even
if Redis has one.

### Redis keys (per sale, tag `{s:<id>}`)

| Key | Type | Content |
|---|---|---|
| `sale:` | hash | Config copied from Postgres (start, end, hold seconds, price, capacity) |
| `stock:` | string | Units left. Missing = not initialised |
| `buyers:` | hash | userId → `rid|expiresAtMs` for live reservations |
| `holds:` | zset | rid → expiry ms (swept) |
| `res:<rid>` | hash | user, status, expires_at, amount, payment_id |
| `events:` | stream | RESERVED / PAID / EXPIRED / VOID for the order writer |
| `qevents:` | stream | JOINED / ADMITTED for the queue writer |
| `idem:<user>:<key>` | string | `rid|expiresAtMs`, 10 min TTL |
| `q:seq:`, `q:pos:`, `q:serving:` | string, hash, string | Queue counter, positions, global "now serving" |
| `q:admitted:` | zset | Outstanding purchase tokens (expiry as score) |
| `q:tickguard:`, `q:ticks:`, `q:rate:` | | Admission controller state |
| `paused:`, `recover:`, `soldout:` | string | Recovery flag, recovery request, sold-out time |
| `stats:` | hash | Counters for the dashboard |

Durability: AOF with `appendfsync everysec` (at most about 1 s of writes lost on a crash), and
`maxmemory-policy noeviction`. Evicting a reservation would be silent data loss, so it is better
for writes to fail loudly.

---

## 5. Waiting room

### Join (`join.lua`)

`POST /api/sales/{id}/queue/join`

1. Refused before `starts_at`, measured on the Redis clock (425 TOO_EARLY). The client clock is only
   used for the countdown.
2. If the user already has a position, the same one is returned. Joining is idempotent, and two
   simultaneous joins by one user get one position.
3. Otherwise `INCR q:seq` gives the next position. A `JOINED` event goes to `qevents`.
4. The response carries a **signed queue token** (type Q): `HMAC-SHA256(secret, type|sale|user|position|issuedAt)`.

**Hardening.** If Redis lost the position (restart), a user who still holds a valid queue token is
re-seated at the position in the token instead of being sent to the back. The token is the user's
proof of place.

Joining can require a small SHA-256 proof-of-work from `GET /queue/challenge`. The difficulty is
`queuex.queue.pow-difficulty-bits` (`QUEUEX_POW_BITS`, 0 = off, the default for load tests). At
about 16 bits (some 65,000 hashes) it costs a browser around a second and makes 10,000 bot accounts
expensive.

### One cacheable number

`GET /api/sales/{id}/queue/serving` → `{ serving, soldOut, paused, ... }`

It is the same for everyone, so Nginx caches it for 1 second with `proxy_cache_lock on`: when the
entry expires, one request goes upstream and the rest wait for it. Clients already know their own
position (it is in their token) and poll every 2-4 s with random jitter.

### Admission controller (`admit_tick.lua`)

Every instance calls it every 250 ms. A guard key holding the last tick second makes it advance
**at most once per second for the whole cluster**. Leader election is not involved, so a leader
failover cannot cause a missed or doubled tick.

```
headroom = ceil(stock × over_admit_factor) − outstanding_purchase_tokens − unclaimed_recent_admits
admit    = min(rate, headroom, joined − serving)
```

- **Hardening.** The draft admitted `min(rate, stock)` each second. With 3 pairs left and a rate of
  200, that would let 200 people in every second for pairs that were never there. Headroom counts
  tokens already handed out and admits from the last `claim-window` seconds that have not been
  claimed yet, so it does not let in more people than the stock can serve.
- When stock and holds both reach 0, `soldout:` is set with a timestamp, and `/serving` reports it on
  the next cache refresh, well within the 5-second target.
- While the sale is paused for recovery, admission stops and clients see "paused, please wait".

### Purchase token

When `position ≤ serving`, the client calls `POST /queue/admit` with its queue token, and receives
a **purchase token** (type P, 120 s), registered in `q:admitted`. `/reserve` requires it and
`reserve.lua` consumes it, so nobody can skip the queue by calling `/reserve` directly, and a token
cannot be used twice.

---

## 6. Reservations, payment and expiry

### Lifecycle

```
            reserve.lua
 (none) ───────────────▶ HOLD ── webhook captured (CAS HOLD→PAID) ──▶ PAID
                           │
                           └──── sweeper (CAS HOLD→EXPIRED, +1 stock) ──▶ EXPIRED
                                                                         
 HOLD or PAID ── ledger backstop / recovery excess ──▶ VOID (payment refunded, stock recomputed)
 capture for a reservation that is not ours to keep ──▶ refund
```

### Payment against expiry (`transition.lua`)

Both moves out of HOLD are a compare-and-set in one script. Only one can win:

- Return 1: transitioned. Return 2: already in that state with the same payment (an idempotent
  repeat). Return 0: lost (the current status is returned). Return -1: missing. Return -4: paused.
- If the **webhook** wins, the order is PAID.
- If the **sweeper** wins, the late capture loses the CAS and is refunded through the outbox.
- `EXPIRED` from the sweeper also checks, inside the script, that the hold is actually due on the
  Redis clock. A sweeper on a fast-clocked machine cannot expire a hold early.

### Checkout

`POST /api/sales/{saleId}/reservations/{rid}/checkout` creates (or returns) the single
`payment_intent` for the reservation, keyed by reservation id, so the gateway call is idempotent.
It refuses if less than `min-seconds-to-pay` (15 s) is left on the hold, rather than taking money
it will probably have to refund. A FAILED intent can be retried.

### Expiry sweeper

Every second (leader only): `ZRANGEBYSCORE holds -inf now LIMIT 0 100`, then for each due hold:

**Hardening.** The draft expired blindly. If the gateway had captured the payment but the webhook was
still in flight, the pair went back on sale and the buyer was refunded for an on-time payment. Now,
before expiring, the sweeper:

1. Looks in Postgres for a capture for that reservation. If there is one, it applies PAID.
2. If an intent exists and is still processing, it asks the gateway for the payment's state, and
   waits up to `processing-grace-seconds` (60 s) for a pending payment.
3. Only then runs `transition.lua EXPIRED`.

Keyspace TTL notifications are not used. They are fire-and-forget pub/sub and are lost if no one is
listening. A sorted set swept by a worker is reliable.

### Webhook (`POST /api/webhooks/payments`)

1. Verify `X-Gateway-Signature = hex(HMAC-SHA256(secret, timestamp + "." + body))` with a
   constant-time compare, and reject an `X-Gateway-Timestamp` outside `webhook-tolerance-seconds`
   (300 s) to stop replays.
2. In **one Postgres transaction**: insert `webhook_events` (`ON CONFLICT DO NOTHING`; a duplicate
   returns 200 immediately), record the effects (capture, failure, refund), and commit.
3. Apply the Redis transition. If the transition loses, the capture is marked REFUND_PENDING.
4. Return 2xx. Anything else makes the gateway retry.

**Hardening.**

- **Mark processed with the effects, not before them.** The draft inserted the event id first and
  then did the work. A crash in between left the event marked as done with no capture recorded,
  and the gateway's retry was then dropped as a duplicate. Money was lost (I4). Both now commit
  in one transaction.
- **Out-of-order events.** `payment.failed` only changes an intent that is still CREATED, so a
  late failure never downgrades a capture. A `refund.processed` that arrives before its capture is
  recorded as REFUNDED at once, and the later capture cannot overwrite it.
- **If Redis is down,** the capture is still committed to Postgres and the webhook returns 200.
  The reconciler heals it into PAID once Redis is back. The gateway keeps no state on our behalf.

### Refund outbox

Refunds are never sent inline. A refund is a row in `payments` with status REFUND_PENDING.
`RefundWorker` (every 2 s, leader) calls the gateway with an idempotency key per payment and retries
with a growing backoff (2 s per attempt, capped at 60 s). The row becomes REFUNDED when the gateway confirms, either by the call's
response or by the `payment.refunded` webhook, whichever comes first. A gateway outage delays
refunds but cannot lose them.

---

## 7. Redis to Postgres: the fenced stream writer

`OrderWriter` (stream `events:`) and `QueueEventWriter` (stream `qevents:`) extend
`FencedStreamWriter`.

- **One ordered writer per stream.** The draft used a consumer group with several workers and
  `XAUTOCLAIM`. That runs events out of order: an EXPIRED event could be applied before the
  RESERVED event it refers to. Order matters here, so exactly one instance (the leader) writes, and
  all instances use the same consumer name, `writer`. A new writer first re-reads the previous
  writer's pending entries in order, then new ones.
- **Fencing.** Taking over a stream increments a token in `writer_fence`. Every batch transaction
  checks the token with `SELECT ... FOR UPDATE`. A paused old writer (long GC, network partition)
  that wakes up finds a newer token, rolls back and steps down. Two writers can never both commit.
- **XACK after commit.** Delivery is at least once, and every write is idempotent
  (`ON CONFLICT (reservation_id) DO UPDATE` with state-precedence rules), so a replay is harmless.
- **Poison entries.** A batch that keeps failing is retried one entry at a time. An entry that fails
  5 times is parked in `stream_dead_letters` and acknowledged, so one bad entry cannot block the
  stream. Dead letters are counted as an OPS violation in the reconciler.
- The leader lease is 6 s with renewal every 3 s (`lock_renew.lua` / `lock_release.lua`, which check
  the owner). Losing the lease stops the writers immediately (`onStepDown`).

**Hardening (found under load).** With virtual threads on, Spring Boot's default scheduler runs every
fixed-delay job on one thread. When the connection pool was saturated, the reconciler waited 3 s
per sale for a connection, the leader renewal behind it ran late, and the local lease lapsed every
few seconds, stalling the writers. Jobs now run on their own pool (`SchedulingConfig`), so a slow
job cannot delay the lease. A per-sale lock also keeps one drain per stream at a time.

---

## 8. Redis loss and recovery

`RecoveryService` checks each active sale every 500 ms:

- **Redis restarted** (the `run_id` changed), or
- **state is missing** (`stock:` or `sale:` gone, for example after a wipe or a failover to an empty
  replica).

Either one sets `paused:` and requests recovery. Reserve, admit and transitions refuse while paused
(clients see "paused", not errors). One instance takes the recovery lock and rebuilds:

1. Read every reservation hash still in Redis. These include decisions the writer has not copied
   to Postgres yet, so nothing in the stream is lost by not draining it first.
2. Take the **union** of those and the Postgres orders. When they disagree, the stronger
   state wins: **VOID > PAID > EXPIRED > HOLD**. Payments captured in Postgres also mark the
   reservation PAID.
3. If the live total is over capacity (possible only if both sides lost writes in different ways),
   void the newest holds beyond capacity, then the newest PAID, refunding them. They are logged as
   `RECOVERY_CAPACITY`.
4. Recompute `stock = capacity − live`, rebuild `buyers` and `holds`, and restore queue state from
   `queue_entries` and `admissions`. Decisions made here (voids, restored PAID) go back to Postgres
   through the same ordered stream.
5. Clear `paused:`.

**Hardening.** The draft rebuilt from Postgres only (`stock = initial − count(HELD, PAID)`). Up to
the last second of reservations exist only in Redis or the unacknowledged stream at the moment of a
crash. A Postgres-only rebuild resells those pairs. The union-merge with the ledger backstop keeps
both sources' facts and refuses to exceed capacity.

**Hardening (found in testing).** Creating a sale wrote Postgres first and initialised Redis after the
commit. In that gap another instance saw an active sale with no Redis state, flagged it as "state
missing" and paused it. Redis is now initialised inside the creation transaction, before commit, so
no instance can see the sale before its Redis state exists.

**Hardening (found in the Redis kill test).** Recovery itself took a fraction of a second, but
the apps reconnected 7-13 s after Redis was back. Two causes: Lettuce backs off up to 30 s between
reconnect attempts, and the JDK caches a failed DNS lookup for 10 s (a restarted container is
briefly unresolvable). The backoff is now capped at 1 s (`RedisConfig`), and the DNS cache is
set in `main` to 0 s for failures and 5 s for successes. These are security properties, so
`-Dsun.net.inetaddr.*` flags would not override them. Measured result: reconnected before Redis
had finished loading its AOF, and the sale was serving again 0.14 s after Redis was ready.

`RecoveryTest` wipes Redis mid-sale and checks that the invariants hold and that the sale resumes.
`chaos/run.sh restart-redis` does the same against the running stack.

---

## 9. Reconciliation

Every 10 s (leader) and on demand (`POST /admin/sales/{id}/reconcile`):

| Check | Rule |
|---|---|
| I1 | Redis: `stock + holds + paid = capacity`. Postgres: `live HELD + PAID ≤ capacity` and equals `sale_ledger.live` |
| I2 | No reservation with more than one kept capture |
| I3 | No user with two live orders |
| I4 | Every capture is attached to a PAID order or is REFUND_PENDING / REFUNDED. Captures stranded by a Redis outage are healed to PAID |
| I5 | Admissions are in position order |
| OPS | Dead letters, refunds stuck past their retry limit |

The report is stored in Redis (`reconcile:`), so every instance exports the same
`queuex_invariant_violations` gauge, not only the leader. A short grace period skips events still
in flight in the stream, so normal lag is not reported as a violation.

---

## 10. Edge, load shedding and bots

| Defence | How |
|---|---|
| Static assets never touch Java | The React build is baked into the Nginx image |
| Cache the hot read | `/queue/serving` cached 1 s, `proxy_cache_lock on`, `X-Cache` header |
| Shed load fast | `limit_req` per IP (`QUEUEX_IP_RATE` / `QUEUEX_IP_BURST`) and per token, in the app per user (`limits.per-user-per-second`). All return **429 with `Retry-After`** |
| DB or Redis trouble | Hikari waits at most 3 s, then the app returns **503 with `Retry-After: 2`** instead of hanging |
| Retries | `proxy_next_upstream error timeout http_502 non_idempotent`. Safe for POSTs because reserve, checkout and admit are idempotent |
| Clients back off | The frontend honours `Retry-After` with jitter |
| Bots | Login required, optional proof-of-work to join, signed tokens with types (session, queue, purchase, proof-of-work challenge) that cannot be swapped, one position per user |
| Internals hidden | `/actuator` is 403 at the edge; `/admin` needs `X-Admin-Key` |

**Hardening (found under load).** The first edge config listed `http_503` in `proxy_next_upstream`.
Under contention the app correctly answered 503 (pool exhausted), Nginx counted each one as an
upstream failure, ejected both instances, and turned a short overload into "no live upstreams" 502s
for everyone. 503 is now passed through to the client with its `Retry-After`, and an instance is
ejected only on connection errors or timeouts (`max_fails=5 fail_timeout=2s`).

**Note on per-IP limits.** Many Indian mobile users share a carrier-grade NAT IP. A strict per-IP
limit would block whole neighbourhoods. The per-IP limit is set high and the real limit is per user
and per token.

---

## 11. API

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/auth/register`, `/api/auth/login` | Returns a session token |
| GET | `/api/auth/me` | Current user |
| GET | `/api/time` | Redis time, for countdown sync |
| GET | `/api/sales`, `/api/sales/{id}` | Sale list and details |
| GET | `/api/sales/{id}/queue/challenge` | Proof-of-work challenge |
| POST | `/api/sales/{id}/queue/join` | `{position, queueToken}`, idempotent |
| GET | `/api/sales/{id}/queue/serving` | `{serving, soldOut, paused}`, same for everyone, edge-cached |
| POST | `/api/sales/{id}/queue/admit` | Queue token → 120 s purchase token |
| POST | `/api/sales/{id}/reserve` | Purchase token + `Idempotency-Key` → `{reservationId, expiresAt}` or SOLD_OUT / ALREADY_HAVE_ONE / PAUSED |
| GET | `/api/sales/{id}/reservations/{rid}` | HOLD (time left), PAID, EXPIRED, VOID, plus payment status |
| POST | `/api/sales/{id}/reservations/{rid}/checkout` | Creates or returns the payment, idempotent |
| POST | `/api/webhooks/payments` | Gateway webhook (HMAC, timestamped, deduped) |
| POST | `/api/bench/sales/{id}/reserve` | Benchmark reserve with the selected strategy (test auth only) |
| GET/POST | `/admin/sales` | List, create |
| GET | `/admin/sales/{id}/stats`, `/report`, `/bench` | Live stats, post-sale report, benchmark report |
| POST | `/admin/sales/{id}/strategy`, `/bench/reset`, `/reconcile`, `/recover` | Benchmark and operations |
| POST | `/admin/chaos/kill-instance`, `/gateway`, `/db-latency`, `/redis-wipe/{id}` | Chaos (404 unless `queuex.chaos-enabled`) |

Errors are JSON `{error, message}` with conventional status codes: 401, 403, 404, 409, 425 TOO_EARLY,
429, 503.

---

## 12. Frontend

Customer flow (`SalePage.tsx`), a state machine that survives refresh (`localStorage`):
countdown (server-synced) → join (proof-of-work runs in the browser) → waiting (jittered polling of
`/serving`) → admitted → reserve → hold timer → checkout → paid, or expired / sold out / paused.

Clock sync is NTP-style: `offset = server − (t0 + t1) / 2`, best of several samples. The countdown
is cosmetic; the server enforces the start time.

Admin war room (`Admin.tsx`): stat tiles (stock, holds, paid, in queue, now serving, invariant
violations), live line charts updated every second (requests/s, admit rate, stock draining), the
reconcile report, controls for strategy, recovery and chaos, and a create-sale form.

---

## 13. Mock payment gateway

`gateway/server.js` is a dependency-free Node service with chaos knobs set via
`POST /admin/chaos/gateway`:

| Knob | Effect |
|---|---|
| `latency` | Delay on every call |
| `failure` | Share of payments that fail |
| `duplicate` | Sends each webhook more than once |
| `late` | Delays webhooks (exercises the sweeper's grace check) |
| `out_of_order` | Sends events in the wrong order |
| `bad_signature` | Sends some webhooks with a wrong HMAC (must be rejected) |

Payment creation and refunds are idempotent by key. Webhooks are retried until they get a 2xx.

---

## 14. Testing, load and chaos

### Automated tests (Testcontainers, real Postgres and Redis)

| Suite | What it proves |
|---|---|
| `TokenServiceTest` | Tokens cannot be forged, expired, or swapped between types |
| `ReservationScriptsTest` | Reserve and transition scripts: replay, one per user, sold out, NOT_READY, CAS outcomes |
| `StrategyConcurrencyTest` | Under real concurrency A oversells and B-F never do |
| `OrderWriterTest` | Fencing, idempotent replay, ledger backstop voids the excess |
| `PurchaseFlowTest` | Full flow with a fake gateway: pay vs. expiry race, late capture is refunded, refund retries, grace period, duplicate and bad-signature webhooks |
| `RecoveryTest` | Redis wiped mid-sale: union-merge, excess voided, invariants hold |
| `AdmissionTest` | One tick per second cluster-wide, headroom cap, sold-out flag, fairness |

### Load (`loadtest/`, k6)

| Script | Scenario |
|---|---|
| `l1_contention.js` | Benchmark: N buyers race for 500 units with one strategy. `bench_all.sh` runs all six. Units sold and oversell are read from the server (claim rows, or Redis stock), not counted from client responses |
| `l2_spike.js` | 0 → peak arrival rate at the start second |
| `l3_polling.js` | Many clients polling `/serving`; checks the edge cache hit rate |
| `l4_journey.js` | Full journey including payment, with gateway chaos; teardown asserts 0 violations |
| `l5_soak.js` | Long steady load: leaks, stream lag |
| `l6_breaking.js` | Increase until it breaks; find the knee |

Be honest about "100,000 users": one laptop cannot generate or serve 100,000 real connections.
Publish what was measured, on what hardware, and extrapolate only with the measured per-request cost.

### Chaos (`chaos/run.sh`)

`kill-instance`, `kill-writer` (kills whichever instance holds the leader lease), `restart-redis`,
`slow-postgres` (Toxiproxy latency), `webhook-chaos`, `early-join`, `during-l4 <action>` (runs an
action in the middle of L4), `reconcile`.

---

## 15. Observability

Metrics (Micrometer, `/actuator/prometheus` on each instance, histograms enabled):

- `queuex_reserve_total{result}`, `queuex_reserve_latency`, `queuex_join_latency` (histograms)
- `queuex_queue_length`, `queuex_queue_serving`, `queuex_admit_rate`, `queuex_serving_requests_total`
- `queuex_stock_remaining`, `queuex_holds_active`, `queuex_paid`, `queuex_paused`
- `queuex_stream_lag_orders`, `queuex_stream_lag_queue` (pending + lag)
- `queuex_shed_total{layer}` (429s by layer)
- `queuex_invariant_violations{sale}`, which must be 0
- `queuex_backstop_voids_total`, `queuex_recoveries_total`, `queuex_refunds_total`,
  `queuex_stream_dead_letters_total`
- JVM, Hikari and HTTP server metrics from Spring Boot

Grafana (`monitoring/grafana/dashboards/queuex.json`) is provisioned with a war-room dashboard.
Prometheus alert rules (`monitoring/alerts.yml`) fire on any invariant violation, any backstop
void, order-stream lag over 1,000, new dead letters, and a sale stuck in paused.

---

## 16. Running in production

The compose file is a test rig with test auth and chaos switched on. For anything real:

- `QUEUEX_STRICT_SECRETS=true`. Startup fails if the token secret, admin key or webhook secret is
  still a development default (`SecretsGuard`).
- `QUEUEX_TEST_AUTH=false` and `QUEUEX_CHAOS=false` (both false by default in
  `application.yml`).
- Redis: AOF on, `noeviction`, a replica with Sentinel or a managed service. Recovery handles a
  failover to a replica that is behind.
- Size Hikari and `queuex.admission.rate` from L1 and L6 results, not guesses.
- Give every app container a memory limit. The JVM sizes its heap from the limit
  (`MaxRAMPercentage=75`); without one it sizes it from the whole host, and two instances plus
  Postgres and Redis can push the host into swap. The compose file sets 1 GB (`QUEUEX_APP_MEMORY`).
- Put a CDN in front of the edge for static files and for `/serving`.

---

## 17. Known limits

- One Redis primary per sale is the throughput ceiling for that sale. For very large catalogues,
  shard sales across Redis nodes (the hash tags already allow it). Stock inside one sale could be
  split across keys the way strategy F splits rows.
- The single ordered writer caps how fast Postgres catches up (batches of 100 every 100 ms). That is
  far above what one sale produces, but it shows up as stream lag in L5.
- Proof-of-work slows bots down; it does not stop a well-funded one. Real deployments add device and
  payment-instrument signals.
- `per_user_limit` is fixed at 1. Larger limits need a counter instead of the `buyers` hash.
