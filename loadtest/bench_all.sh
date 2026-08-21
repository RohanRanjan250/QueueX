#!/usr/bin/env bash
# Runs L1 for all six strategies and prints the benchmark table (Markdown).
# Start the stack with a high per-IP limit first:  QUEUEX_IP_RATE=1000000r/s docker compose up -d
set -euo pipefail
cd "$(dirname "$0")/.."
export BUYERS=${BUYERS:-5000} UNITS=${UNITS:-500}
for s in NAIVE PESSIMISTIC CONDITIONAL OPTIMISTIC REDIS_LUA SHARDED; do
  echo "== $s"
  k6 run --quiet -e STRATEGY=$s -e BUYERS=$BUYERS -e UNITS=$UNITS loadtest/l1_contention.js >/dev/null 2>&1 || true
done
python3 - <<'PY'
import json, os
rows = []
for s, label in [("NAIVE", "A Naive"), ("PESSIMISTIC", "B FOR UPDATE"), ("CONDITIONAL", "C Conditional UPDATE"),
                 ("OPTIMISTIC", "D Optimistic"), ("REDIS_LUA", "E Redis Lua"), ("SHARDED", "F Sharded rows")]:
    p = f"loadtest/results/l1_{s}.json"
    if not os.path.exists(p):
        rows.append(f"| {label} | (not run) | | | | | |"); continue
    r = json.load(open(p))
    rows.append(f"| {label} | {r['reserve_rps']:.0f} | {r['reserve_p50_ms']:.1f} ms | {r['reserve_p99_ms']:.1f} ms | "
                f"{r['won']} | **{r['oversold']}** | {r.get('retries', 0)} |")
print("| Strategy | Requests/s | p50 | p99 | Units sold (of %s) | Oversold | Retries |" % os.environ.get("UNITS", "500"))
print("|---|---|---|---|---|---|---|")
print("\n".join(rows))
PY
