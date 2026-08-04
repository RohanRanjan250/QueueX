-- QueueX schema. Postgres is the durable source of truth for orders and money.
-- Money is always integer paise, never floating point.

CREATE TABLE users (
  id              BIGSERIAL PRIMARY KEY,
  username        TEXT NOT NULL UNIQUE CHECK (username ~ '^[a-zA-Z0-9_.-]{3,32}$'),
  password_hash   TEXT NOT NULL,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE sales (
  id              BIGSERIAL PRIMARY KEY,
  name            TEXT NOT NULL,
  price_paise     BIGINT NOT NULL CHECK (price_paise > 0),
  initial_stock   INT NOT NULL CHECK (initial_stock > 0),
  per_user_limit  INT NOT NULL DEFAULT 1 CHECK (per_user_limit = 1),
  hold_seconds    INT NOT NULL DEFAULT 300 CHECK (hold_seconds BETWEEN 30 AND 3600),
  starts_at       TIMESTAMPTZ NOT NULL,
  ends_at         TIMESTAMPTZ,
  status          TEXT NOT NULL DEFAULT 'SCHEDULED'
                  CHECK (status IN ('SCHEDULED', 'LIVE', 'SOLD_OUT', 'ENDED')),
  bench_strategy  TEXT NOT NULL DEFAULT 'REDIS_LUA',
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  CHECK (ends_at IS NULL OR ends_at > starts_at)
);

-- Durable oversell backstop. Every live (HELD or PAID) order must claim a slot here,
-- and the CHECK makes it impossible for Postgres to record more live orders than stock,
-- even if Redis is wrong after a crash.
CREATE TABLE sale_ledger (
  sale_id         BIGINT PRIMARY KEY REFERENCES sales(id),
  capacity        INT NOT NULL,
  live            INT NOT NULL DEFAULT 0,
  CHECK (live >= 0 AND live <= capacity)
);

-- Benchmark-only stock for the SQL strategies (B, C, D).
CREATE TABLE inventory (
  sale_id         BIGINT PRIMARY KEY REFERENCES sales(id),
  remaining       INT NOT NULL CHECK (remaining >= 0),
  version         BIGINT NOT NULL DEFAULT 0
);

-- Benchmark-only stock for strategy F.
CREATE TABLE inventory_shards (
  sale_id         BIGINT NOT NULL REFERENCES sales(id),
  shard_no        INT NOT NULL,
  remaining       INT NOT NULL CHECK (remaining >= 0),
  PRIMARY KEY (sale_id, shard_no)
);

-- Benchmark claims. Deliberately no uniqueness, so strategy A's oversell is visible.
CREATE TABLE bench_claims (
  id              BIGSERIAL PRIMARY KEY,
  sale_id         BIGINT NOT NULL REFERENCES sales(id),
  user_id         BIGINT NOT NULL,
  strategy        TEXT NOT NULL,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX bench_claims_sale ON bench_claims (sale_id, strategy);

CREATE TABLE orders (
  id              BIGSERIAL PRIMARY KEY,
  reservation_id  UUID NOT NULL UNIQUE,
  sale_id         BIGINT NOT NULL REFERENCES sales(id),
  user_id         BIGINT NOT NULL,
  amount_paise    BIGINT NOT NULL CHECK (amount_paise > 0),
  status          TEXT NOT NULL CHECK (status IN ('HELD', 'PAID', 'EXPIRED', 'VOID')),
  void_reason     TEXT,
  payment_id      TEXT,
  expires_at      TIMESTAMPTZ NOT NULL,
  paid_at         TIMESTAMPTZ,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- Invariant I3 at the database level: one live order per user per sale.
CREATE UNIQUE INDEX one_live_order_per_user
  ON orders (sale_id, user_id) WHERE status IN ('HELD', 'PAID');
CREATE INDEX orders_sale_status ON orders (sale_id, status);

-- One gateway payment per reservation, created at checkout.
CREATE TABLE payment_intents (
  payment_id      TEXT PRIMARY KEY,
  reservation_id  UUID NOT NULL UNIQUE,
  sale_id         BIGINT NOT NULL REFERENCES sales(id),
  user_id         BIGINT NOT NULL,
  amount_paise    BIGINT NOT NULL,
  status          TEXT NOT NULL DEFAULT 'CREATED',
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Captured money. Status only moves forward: CAPTURED -> REFUND_PENDING -> REFUNDED.
CREATE TABLE payments (
  id                 BIGSERIAL PRIMARY KEY,
  gateway_payment_id TEXT NOT NULL UNIQUE,           -- invariant I2: recorded once
  reservation_id     UUID,
  sale_id            BIGINT,
  amount_paise       BIGINT NOT NULL,
  status             TEXT NOT NULL CHECK (status IN ('CAPTURED', 'REFUND_PENDING', 'REFUNDED')),
  refund_reason      TEXT,
  refund_attempts    INT NOT NULL DEFAULT 0,
  captured_at        TIMESTAMPTZ,
  refunded_at        TIMESTAMPTZ,
  created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at         TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX payments_status ON payments (status);
CREATE INDEX payments_reservation ON payments (reservation_id);

-- Processed gateway events. Written in the same transaction as their effects,
-- so a crash mid-processing never marks an event as done.
CREATE TABLE webhook_events (
  event_id        TEXT PRIMARY KEY,
  type            TEXT NOT NULL,
  received_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Fencing tokens for the single ordered stream writer (one row per stream).
CREATE TABLE writer_fence (
  stream          TEXT PRIMARY KEY,
  token           BIGINT NOT NULL
);

-- Queue audit trail (invariant I5) and Redis recovery source.
CREATE TABLE queue_entries (
  sale_id         BIGINT NOT NULL,
  user_id         BIGINT NOT NULL,
  position        BIGINT NOT NULL,
  joined_at       TIMESTAMPTZ NOT NULL,
  PRIMARY KEY (sale_id, user_id)
);

CREATE TABLE admissions (
  stream_id         TEXT PRIMARY KEY,
  sale_id           BIGINT NOT NULL,
  user_id           BIGINT NOT NULL,
  position          BIGINT NOT NULL,
  serving_at_admit  BIGINT NOT NULL,
  admitted_at       TIMESTAMPTZ NOT NULL
);
CREATE INDEX admissions_sale ON admissions (sale_id);

-- Stream entries that failed repeatedly. Parked here (and alerted on) so one bad entry
-- cannot block the ordered stream forever.
CREATE TABLE stream_dead_letters (
  id              BIGSERIAL PRIMARY KEY,
  stream          TEXT NOT NULL,
  entry_id        TEXT NOT NULL,
  payload         TEXT NOT NULL,
  error           TEXT NOT NULL,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (stream, entry_id)
);
