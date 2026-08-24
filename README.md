# QueueX

A flash-sale engine: 500 units, a stampede of buyers in the same second, and exactly 500 sold.
It never oversells, never keeps money for a pair it did not deliver, admits buyers in the order they
joined, and keeps working through crashed instances, Redis restarts, a slow database and a
misbehaving payment gateway.

The full design, including every failure case and how it is handled, is in
[docs/DESIGN.md](docs/DESIGN.md).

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
