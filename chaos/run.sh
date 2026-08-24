#!/usr/bin/env bash
# QueueX chaos experiments against the local docker compose stack.
#   chaos/run.sh <experiment> [args]
# Experiments:
#   kill-instance [app1|app2]   hard-kill one app container, restart it after 15 s
#   kill-writer                 hard-kill whichever instance is the leader (runs the order writer)
#   restart-redis               SIGKILL Redis mid-sale, then start it again (AOF reload + app recovery)
#   slow-postgres <ms>          add latency between the apps and Postgres (0 removes it)
#   webhook-chaos on|off        30% duplicate, 5% late, 10% failed, 20% out-of-order, 1% forged webhooks
#   early-join                  try to join a sale that starts in an hour (must be refused)
#   during-l4 <experiment>      run the L4 journey and fire <experiment> 20 s into it
#   reconcile <saleId>          print the invariant report
set -euo pipefail
cd "$(dirname "$0")/.."
BASE=${BASE:-http://localhost:8080}
ADMIN_KEY=${ADMIN_KEY:-dev-admin-key}
H=(-H "X-Admin-Key: $ADMIN_KEY" -H "Content-Type: application/json")
ts() { date "+%H:%M:%S"; }

case "${1:-}" in
  kill-instance)
    target=${2:-app1}
    echo "$(ts) killing $target"
    docker compose kill -s SIGKILL "$target"
    sleep 15
    docker compose start "$target"
    echo "$(ts) $target restarted"
    ;;
  kill-writer)
    leader=$(docker compose exec -T redis redis-cli GET queuex:leader | tr -d '\r')
    target=${leader%%-*}
    echo "$(ts) leader is $leader, killing $target"
    docker compose kill -s SIGKILL "$target"
    sleep 15
    docker compose start "$target"
    echo "$(ts) $target restarted"
    ;;
  restart-redis)
    echo "$(ts) SIGKILL redis"
    docker compose kill -s SIGKILL redis
    sleep 3
    docker compose start redis
    echo "$(ts) redis started; apps detect the new run_id, pause, rebuild and resume"
    ;;
  slow-postgres)
    curl -fsS -XPOST "$BASE/admin/chaos/db-latency" "${H[@]}" -d "{\"latencyMs\": ${2:-500}}"; echo
    ;;
  webhook-chaos)
    if [ "${2:-on}" = on ]; then
      body='{"duplicate_rate":0.3,"late_rate":0.05,"late_ms":360000,"failure_rate":0.1,"out_of_order_rate":0.2,"bad_signature_rate":0.01}'
    else
      body='{"duplicate_rate":0,"late_rate":0,"failure_rate":0,"out_of_order_rate":0,"bad_signature_rate":0}'
    fi
    curl -fsS -XPOST "$BASE/admin/chaos/gateway" "${H[@]}" -d "$body"; echo
    ;;
  early-join)
    starts=$(python3 -c "import datetime;print((datetime.datetime.now(datetime.timezone.utc)+datetime.timedelta(hours=1)).isoformat())")
    id=$(curl -fsS -XPOST "$BASE/admin/sales" "${H[@]}" -d "{\"name\":\"clock test\",\"pricePaise\":100,\"initialStock\":1,\"startsAt\":\"$starts\"}" \
      | python3 -c "import sys,json;print(json.load(sys.stdin)['id'])")
    curl -sS -w "  -> HTTP %{http_code}\n" -XPOST "$BASE/api/sales/$id/queue/join" -H "X-Test-User: 1" -H "Content-Type: application/json" -d '{}'
    ;;
  during-l4)
    exp=${2:?experiment name}
    shift 2
    echo "$(ts) starting L4; firing '$exp' in 20 s"
    (sleep 20; "$0" "$exp" "$@") &
    k6 run -e BUYERS="${BUYERS:-2000}" -e UNITS="${UNITS:-200}" loadtest/l4_journey.js
    wait
    ;;
  reconcile)
    curl -fsS -XPOST "$BASE/admin/sales/${2:?saleId}/reconcile" "${H[@]}" | python3 -m json.tool
    ;;
  *)
    sed -n '2,15p' "$0"
    exit 1
    ;;
esac
