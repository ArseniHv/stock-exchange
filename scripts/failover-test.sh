#!/usr/bin/env bash
# Failover check: starts 3 instances behind nginx, keeps trading while instances are killed
# through POST /chaos, and checks that
#   1. every trade request still got 200 (nginx retried on the surviving instances),
#   2. no stock was created or lost (bank + all wallets = the starting supply),
#   3. the audit log has exactly one entry per successful trade.
# Needs Docker with Compose v2, curl and bash. Usage: scripts/failover-test.sh [requests] [kills]
set -euo pipefail

REQUESTS=${1:-300}
KILLS=${2:-5}
SUPPLY=1000
WALLETS=5
export PORT=${PORT:-18080}
BASE="http://localhost:$PORT"
cd "$(dirname "$0")/.."

cleanup() { docker compose down -v --remove-orphans >/dev/null 2>&1 || true; }
trap cleanup EXIT

echo "Starting 3 app instances, nginx and Redis on port $PORT..."
docker compose up -d --build --scale app=3 >/dev/null

for _ in $(seq 1 90); do
  if [ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/stocks")" = "200" ]; then break; fi
  sleep 1
done
[ "$(curl -s -o /dev/null -w '%{http_code}' "$BASE/stocks")" = "200" ] || { echo "Service did not come up"; exit 1; }

curl -sf -X POST "$BASE/stocks" -H 'Content-Type: application/json' \
  -d "{\"stocks\":[{\"name\":\"AAPL\",\"quantity\":$SUPPLY}]}" >/dev/null

ok=0; failed=0; kill_every=$(( REQUESTS / (KILLS + 1) ))
for i in $(seq 1 "$REQUESTS"); do
  if [ $(( i % kill_every )) -eq 0 ] && [ $(( i / kill_every )) -le "$KILLS" ]; then
    # The instance that takes this request exits without answering; that's the point.
    curl -s -o /dev/null -X POST "$BASE/chaos" || true
    echo "  request $i: killed one instance"
  fi
  wallet="w$(( i % WALLETS ))"
  if [ $(( i % 3 )) -eq 0 ]; then type=sell; else type=buy; fi
  code=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$BASE/wallets/$wallet/stocks/AAPL" \
    -H 'Content-Type: application/json' -d "{\"type\":\"$type\"}")
  case "$code" in
    200) ok=$((ok + 1)) ;;
    400) ;;  # a sell from an empty wallet: a correct refusal, not a failover problem
    *) failed=$((failed + 1)); echo "  request $i ($type): HTTP $code" ;;
  esac
done

bank=$(curl -sf "$BASE/stocks" | grep -o '"quantity":[0-9]*' | cut -d: -f2)
held=0
for w in $(seq 0 $(( WALLETS - 1 ))); do
  held=$(( held + $(curl -sf "$BASE/wallets/w$w/stocks/AAPL") ))
done
logged=$(curl -sf "$BASE/log" | grep -o '"type"' | wc -l | tr -d ' ')

echo
echo "Trades: $REQUESTS sent, $ok succeeded, $failed failed during $KILLS instance kills"
echo "Stock:  bank $bank + wallets $held = $(( bank + held )) (started with $SUPPLY)"
echo "Audit:  $logged entries for $ok successful trades"

[ "$failed" -eq 0 ] || { echo "FAIL: trade requests failed during failover"; docker compose logs nginx 2>&1 | grep "\[error\]" | sed "s/.*\[error\] [0-9#]*: \*[0-9]* //" | cut -c1-160 | sort | uniq -c | sort -rn | head -5; exit 1; }
[ $(( bank + held )) -eq "$SUPPLY" ] || { echo "FAIL: stock was created or lost"; exit 1; }
[ "$logged" -eq "$ok" ] || { echo "FAIL: audit log doesn't match the successful trades"; exit 1; }
echo "PASS"
