# QueueX

A flash-sale engine: 500 units, a stampede of buyers in the same second, and exactly 500 sold.
It never oversells, never keeps money for a pair it did not deliver, admits buyers in the order they
joined, and keeps working through crashed instances, Redis restarts, a slow database and a
misbehaving payment gateway.

The full design, including every failure case and how it is handled, is in
[docs/DESIGN.md](docs/DESIGN.md).

## Results

Measured on one laptop: Apple M4 (10 cores, 16 GB). Docker Desktop VM with 10 CPUs and 8 GB, running
the whole stack (two app instances, Postgres, Redis, Nginx, gateway, Prometheus, Grafana). k6 2.4
ran on the same machine, so load generator and system under test competed for the same CPUs.
Treat throughput and latency as relative numbers, not capacity claims. Raw output is in
[`loadtest/results/`](loadtest/results/).

### Never oversell: six strategies (L1)

5,000 buyers, 100 at a time, race for 500 units through the edge and both app instances. Each
strategy ran three times; the table shows the median of the three (oversold and errors show the
worst run). Units sold are counted from the store itself (claim rows in Postgres, or Redis stock),
not from responses.

| Strategy | Requests/s | p50 | p99 | Units sold (of 500) | Oversold | Retries | Errors |
|---|---|---|---|---|---|---|---|
| A Naive read-then-write | 1,400 | 54.8 ms | 267 ms | 5,000 | **4,500** | 0 | 0.0% |
| B `SELECT … FOR UPDATE` | 2,002 | 38.3 ms | 167 ms | 500 | **0** | 0 | 0.0% |
| C Conditional `UPDATE` | 2,499 | 21.6 ms | 233 ms | 500 | **0** | 0 | 0.0% |
| D Optimistic (version) | 1,759 | 12.3 ms | 808 ms | 500 | **0** | 5,290 | 0.0% |
| **E Redis + Lua** (production path) | **6,090** | 13.6 ms | **39 ms** | 500 | **0** | 0 | 0.0% |
| F Sharded rows (10) | 2,012 | 44.2 ms | 162 ms | 500 | **0** | 45,024 | 0.0% |

- **A** shows the bug on purpose: every buyer read a positive stock and "won", so 5,000 people
  bought 500 pairs.
- **E** handled about 2.4× the requests of the fastest SQL strategy (C), and its p99 of 39 ms
  compares with 162-808 ms for the SQL strategies.
- **D** is correct but wastes work: 5,290 failed version checks, and the worst p99 of the correct
  strategies. Optimistic locking suits rare conflicts; a flash sale is the opposite.
- **F**'s retries are probes of empty shards. Once stock is gone, every request checks all 10
  shards before it can answer "sold out".
- Run-to-run spread was large for the SQL strategies (C: 2,389 to 3,776 req/s) and small for E
  (5,932 to 6,804 req/s).

### The waiting room absorbs polling (L3)

Clients poll the shared `/queue/serving` number every 2-4 s with jitter. The edge caches it for 1 s.

| Polling clients | Duration | Polls served | Reached Java | p50 | p99 | Errors |
|---|---|---|---|---|---|---|
| 2,000 | 30 s | 14,422 | **17** (0.47/s) | 0.3 ms | 1.9 ms | 0% |
| 10,000 | 45 s | 104,531 | **24** (0.46/s) | 0.3 ms | 513 ms | 0% |

At 10,000 clients the p99 missed the 50 ms target. The median stayed at 0.3 ms; the tail comes from
10,000 connections opened by k6 against Nginx on the same laptop. Java's load stayed flat at under
one request per second either way.

### Full journey with chaos (L4)

Each buyer (a test user) joins the queue, waits for their turn, gets a purchase token, reserves, and pays
through the mock gateway. The gateway was set to misbehave: 30% duplicate webhooks, 20% out of
order, 5% late by 20 s, 10% failed payments, 1% forged signatures, and payment latency of 0.8 s median, 4 s p99.

| Run | Buyers | Units | Paid | Oversold | Invariant checks | Admissions in order |
|---|---|---|---|---|---|---|
| Gateway chaos | 3,000 | 300 | **300** | 0 | 10 / 10 OK | 100% |
| Gateway chaos + **Redis SIGKILL mid-sale** | 2,000 | 200 | **200** | 0 | 10 / 10 OK | 100% |

In the first run one buyer's hold expired after repeated failed payments; the pair went back on
sale and was sold to someone else, so 300 of 300 were still paid. No captured payment was left
without either a PAID order or a refund.

Redis restart timeline (second run, times UTC):

| Time | Event |
|---|---|
| 15:44:44 | Redis killed with SIGKILL, 20 s into the sale |
| 15:44:48.97 | Both app instances reconnected (Redis still loading its AOF) |
| 15:44:49.46 | Redis ready |
| 15:44:49.60 | Sale state rebuilt and unpaused (recovery took 0.14 s) |

Before two fixes found in this test (a capped Redis reconnect backoff, and a shorter JVM DNS cache
for failed lookups), the apps took 7-13 s after Redis was back to reconnect. See
[docs/DESIGN.md §8](docs/DESIGN.md#8-redis-loss-and-recovery).

### Tests

36 tests on real Postgres and Redis (Testcontainers), all passing: token forgery, Lua script
outcomes, the six strategies under 400 concurrent threads, fenced writers, payment against expiry,
refund retries, Redis wipe recovery, and admission order.

## What is in here

| Path | What |
|---|---|
| `backend/` | Java 21, Spring Boot 3.3 API and background workers (Redis Lua hot path, Postgres truth) |
| `frontend/` | React + Vite + TypeScript: waiting room, checkout, admin war room |
| `gateway/` | Mock payment gateway (Node, no dependencies) with chaos knobs |
| `nginx/` | Edge: rate limits, 1 s micro-cache of the queue status, serves the frontend |
| `infra/` | Redis and Toxiproxy config |
| `monitoring/` | Prometheus, alert rules, Grafana dashboard |
| `loadtest/` | k6 scenarios L1-L6 and the strategy benchmark |
| `chaos/` | Chaos scenarios against the running stack |

## Quick start

Needs Docker (with Compose) only.

```sh
docker compose up -d --build
```

| URL | What |
|---|---|
| http://localhost:8080 | Shop and waiting room |
| http://localhost:8080/#/admin | Admin war room (admin key `dev-admin-key`) |
| http://localhost:3000 | Grafana (anonymous viewer) |
| http://localhost:9091 | Prometheus |

Ports can be changed with `QUEUEX_PORT`, `QUEUEX_GRAFANA_PORT` and `QUEUEX_PROMETHEUS_PORT`, for
example `QUEUEX_GRAFANA_PORT=3001 docker compose up -d`.

Create a sale that starts in 30 seconds:

```sh
curl -s -X POST localhost:8080/admin/sales -H 'X-Admin-Key: dev-admin-key' \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"Air QueueX 1\",\"initialStock\":500,\"pricePaise\":999900,\"holdSeconds\":300,
       \"startsAt\":\"$(date -u -v+30S +%Y-%m-%dT%H:%M:%SZ)\"}"
```

(`date -v` is macOS; on Linux use `date -u -d '+30 sec' +%Y-%m-%dT%H:%M:%SZ`.)

## Tests

The tests use Testcontainers with real Postgres and Redis. Java 21 and Maven do not need to be
installed; this runs them in a container:

```sh
make test
```

That is the same as:

```sh
docker run --rm -v "$PWD/backend":/src -w /src -v queuex-m2:/root/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
  -e TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock \
  maven:3.9-eclipse-temurin-21 mvn -B test
```

With JDK 21 installed locally, `cd backend && ./mvnw test` works too.

## Load and chaos

Needs [k6](https://k6.io). The stack must be running, with a high per-IP limit so the load generator
(one IP) is not throttled:

```sh
QUEUEX_IP_RATE=1000000r/s QUEUEX_IP_BURST=100000 docker compose up -d
```

```sh
make bench                         # L1: all six inventory strategies, prints a Markdown table
k6 run loadtest/l2_spike.js        # arrival spike at the start second
k6 run loadtest/l3_polling.js      # many clients polling the cached status
k6 run loadtest/l4_journey.js      # full journey with payments; asserts 0 invariant violations
chaos/run.sh during-l4 restart-redis
chaos/run.sh kill-writer
chaos/run.sh reconcile <saleId>
```

Results are written to `loadtest/results/`. Numbers depend heavily on the machine: on a laptop
with other workloads competing for CPU they are not representative. Record the hardware with the
results.

## Before running it anywhere real

The compose file is a test rig. Test auth (`X-Test-User`) and the chaos API are on in it.

| Setting | Production value |
|---|---|
| `QUEUEX_STRICT_SECRETS` | `true`: startup fails if a secret is still a dev default |
| `QUEUEX_TOKEN_SECRET`, `QUEUEX_WEBHOOK_SECRET`, `QUEUEX_ADMIN_KEY`, `QUEUEX_GATEWAY_API_KEY` | Long random values |
| `QUEUEX_TEST_AUTH`, `QUEUEX_CHAOS` | `false` |
| `QUEUEX_POW_BITS` | About 16 to make joining cost bots something |
| `QUEUEX_ADMIT_RATE`, `QUEUEX_DB_POOL` | Sized from your own L1 and L6 results |

See [docs/DESIGN.md §16](docs/DESIGN.md#16-running-in-production).
