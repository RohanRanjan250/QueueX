#!/usr/bin/env bash
# Runs L1 for all six strategies and prints the benchmark table (Markdown).
# Start the stack with a high per-IP limit first:  QUEUEX_IP_RATE=1000000r/s docker compose up -d
set -euo pipefail
cd "$(dirname "$0")/.."
export BUYERS=${BUYERS:-5000} UNITS=${UNITS:-500}
rm -f loadtest/results/l1_*.json
for s in NAIVE PESSIMISTIC CONDITIONAL OPTIMISTIC REDIS_LUA SHARDED; do
  echo "== $s"
  k6 run --quiet -e STRATEGY=$s -e BUYERS=$BUYERS -e UNITS=$UNITS -e VUS=${VUS:-100} loadtest/l1_contention.js \
    > "loadtest/results/l1_$s.log" 2>&1 || true
done
python3 - <<'PY'
import json, os
f = lambda v, fmt: "n/a" if v is None else fmt.format(v)
rows = []
for s, label in [("NAIVE", "A Naive"), ("PESSIMISTIC", "B FOR UPDATE"), ("CONDITIONAL", "C Conditional UPDATE"),
                 ("OPTIMISTIC", "D Optimistic"), ("REDIS_LUA", "E Redis Lua"), ("SHARDED", "F Sharded rows")]:
    p = f"loadtest/results/l1_{s}.json"
    if not os.path.exists(p):
        rows.append(f"| {label} | (not run) | | | | | | |"); continue
    r = json.load(open(p))
    rows.append(f"| {label} | {f(r.get('reserve_rps'), '{:.0f}')} | {f(r.get('reserve_p50_ms'), '{:.1f} ms')} | "
                f"{f(r.get('reserve_p99_ms'), '{:.1f} ms')} | {f(r.get('won'), '{}')} | **{f(r.get('oversold'), '{}')}** | "
                f"{r.get('retries', 0)} | {f(r.get('failed_rate'), '{:.1%}')} |")
print("| Strategy | Requests/s | p50 | p99 | Units sold (of %s) | Oversold | Retries | Errors |" % os.environ.get("UNITS", "500"))
print("|---|---|---|---|---|---|---|---|")
print("\n".join(rows))
PY
