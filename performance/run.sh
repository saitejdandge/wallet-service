#!/usr/bin/env bash
#
# Runs one performance scenario end to end and writes a result file.
#
#   ./performance/run.sh <scenario> [users] [duration]
#   ./performance/run.sh concurrent-transfers-same-accounts 100 60s
#
# It starts PostgreSQL (Docker) and the wallet-service, runs k6 (Docker), checks the money
# in the database, writes performance/results/<date>_<scenario>_<users>-users.md and stops what it started.
# While k6 runs, its live dashboard is available at http://localhost:5665.
# Needs: docker, curl, jq, and port 8081 free.

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SCENARIOS_DIR="$ROOT/performance/scenarios"
RESULTS_DIR="$ROOT/performance/results"

SCENARIO="${1:-}"
USERS="${2:-100}"
DURATION="${3:-60s}"
POOL_SIZE="${POOL_SIZE:-10}"       # database connections of the wallet-service
INITIAL_AMOUNT=1000000
TRANSFER_AMOUNT=1

POSTGRES_CONTAINER=wallet-postgres
SERVICE_PORT=8081          # not 8080, so it never clashes with the service you run from the IDE
DASHBOARD_PORT=5665
RUN_ID="$(date +%Y%m%d-%H%M%S)"
WORK_DIR="$(mktemp -d)"

command -v docker >/dev/null || export PATH="$HOME/.rd/bin:$PATH"

# On a Mac with a company proxy, Java only trusts the proxy certificate through the Keychain
if [[ "$(uname)" == "Darwin" && -z "${JAVA_TOOL_OPTIONS:-}" ]]; then
  export JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStoreType=KeychainStore -Djavax.net.ssl.trustStore=NONE"
fi

if [[ -z "$SCENARIO" || ! -f "$SCENARIOS_DIR/$SCENARIO/scenario.js" ]]; then
  echo "Usage: ./performance/run.sh <scenario> [users] [duration]"
  echo "Scenarios:"
  ls "$SCENARIOS_DIR" | sed 's/^/  /'
  exit 1
fi

if lsof -ti "tcp:$SERVICE_PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "Port $SERVICE_PORT is already in use. Stop that service first, the test needs to start its own."
  exit 1
fi
if lsof -ti "tcp:$DASHBOARD_PORT" -sTCP:LISTEN >/dev/null 2>&1; then
  echo "Port $DASHBOARD_PORT is already in use. Stop that process first, the live dashboard needs it."
  exit 1
fi

psql_query() {
  docker exec "$POSTGRES_CONTAINER" psql -U wallet -d wallet -A -t -c "$1"
}

SERVICE_PID=""
SAMPLER_PID=""
stop() {   # stop a background process quietly
  kill "$1" 2>/dev/null && { wait "$1"; } 2>/dev/null || true
}
cleanup() {
  [[ -n "$SAMPLER_PID" ]] && stop "$SAMPLER_PID"
  lsof -ti "tcp:$SERVICE_PORT" -sTCP:LISTEN 2>/dev/null | xargs kill 2>/dev/null || true
  [[ -n "$SERVICE_PID" ]] && stop "$SERVICE_PID"
  rm -rf "$WORK_DIR"
}
trap cleanup EXIT

# 1. PostgreSQL
echo "Starting PostgreSQL ($POSTGRES_CONTAINER)..."
if docker ps --format '{{.Names}}' | grep -qx "$POSTGRES_CONTAINER"; then
  :
elif docker ps -a --format '{{.Names}}' | grep -qx "$POSTGRES_CONTAINER"; then
  docker start "$POSTGRES_CONTAINER" >/dev/null
else
  docker run -d --name "$POSTGRES_CONTAINER" \
    -e POSTGRES_USER=wallet -e POSTGRES_PASSWORD=wallet -e POSTGRES_DB=wallet \
    -p 5432:5432 postgres:16-alpine >/dev/null
fi
until docker exec "$POSTGRES_CONTAINER" pg_isready -U wallet -d wallet >/dev/null 2>&1; do sleep 1; done

# 2. wallet-service
echo "Starting wallet-service (connection pool of $POOL_SIZE)..."
(cd "$ROOT" && ./gradlew run --console=plain --args="-P:ktor.deployment.port=$SERVICE_PORT -P:postgres.url=jdbc:postgresql://localhost:5432/wallet -P:postgres.user=wallet -P:postgres.password=wallet -P:postgres.poolSize=$POOL_SIZE") \
  >"$WORK_DIR/service.log" 2>&1 &
SERVICE_PID=$!
for _ in $(seq 1 120); do
  curl -sf "http://localhost:$SERVICE_PORT/health" >/dev/null 2>&1 && break
  if ! kill -0 "$SERVICE_PID" 2>/dev/null; then
    echo "The wallet-service did not start:"; tail -20 "$WORK_DIR/service.log"; exit 1
  fi
  sleep 1
done
curl -sf "http://localhost:$SERVICE_PORT/health" >/dev/null || { echo "The wallet-service did not start in time."; exit 1; }

# 3. observe PostgreSQL while k6 runs: how many sessions wait for a lock, once per second
DEADLOCKS_BEFORE="$(psql_query "SELECT deadlocks FROM pg_stat_database WHERE datname = 'wallet';")"
(
  while true; do
    psql_query "SELECT count(*) FILTER (WHERE wait_event_type = 'Lock')
                FROM pg_stat_activity WHERE datname = 'wallet' AND pid <> pg_backend_pid();" \
      >>"$WORK_DIR/lock-waits.txt" 2>/dev/null || true
    sleep 1
  done
) &
SAMPLER_PID=$!

# 4. k6
echo "Running k6: $SCENARIO, $USERS users, $DURATION..."
echo "Live dashboard: http://localhost:$DASHBOARD_PORT"
set +e
docker run --rm -i \
  -p "$DASHBOARD_PORT:$DASHBOARD_PORT" \
  -v "$SCENARIOS_DIR/$SCENARIO:/scenario:ro" -v "$WORK_DIR:/out" \
  -e BASE_URL="http://host.docker.internal:$SERVICE_PORT" \
  -e K6_WEB_DASHBOARD=true \
  -e K6_WEB_DASHBOARD_HOST=0.0.0.0 \
  -e K6_WEB_DASHBOARD_PORT="$DASHBOARD_PORT" \
  -e USERS="$USERS" -e DURATION="$DURATION" \
  -e INITIAL_AMOUNT="$INITIAL_AMOUNT" -e TRANSFER_AMOUNT="$TRANSFER_AMOUNT" -e RUN_ID="$RUN_ID" \
  grafana/k6 run --quiet --summary-export=/out/summary.json /scenario/scenario.js \
  >"$WORK_DIR/k6.log" 2>&1
K6_EXIT=$?
set -e
stop "$SAMPLER_PID"; SAMPLER_PID=""
if [[ ! -s "$WORK_DIR/summary.json" ]]; then
  echo "k6 did not produce a result:"; tail -20 "$WORK_DIR/k6.log"; exit 1
fi

# 5. read the numbers
SUMMARY="$WORK_DIR/summary.json"
REQUESTS_PER_SECOND="$(jq -r '.metrics.http_reqs.rate' "$SUMMARY" | xargs printf '%.0f')"
P50="$(jq -r '.metrics.http_req_duration.med' "$SUMMARY" | xargs printf '%.1f')"
P95="$(jq -r '.metrics.http_req_duration["p(95)"]' "$SUMMARY" | xargs printf '%.1f')"
P99="$(jq -r '.metrics.http_req_duration["p(99)"]' "$SUMMARY" | xargs printf '%.1f')"
ACCEPTED="$(jq -r '.metrics.transfers_accepted.count // 0' "$SUMMARY")"
REFUSED="$(jq -r '.metrics.transfers_refused.count // 0' "$SUMMARY")"
TOTAL_REQUESTS="$(jq -r '.metrics.http_reqs.count' "$SUMMARY")"
FAILED_REQUESTS="$(jq -r '.metrics.http_req_failed.passes // 0' "$SUMMARY")"

DEADLOCKS_AFTER="$(psql_query "SELECT deadlocks FROM pg_stat_database WHERE datname = 'wallet';")"
DEADLOCKS=$((DEADLOCKS_AFTER - DEADLOCKS_BEFORE))
MAX_LOCK_WAITS="$(sort -n "$WORK_DIR/lock-waits.txt" 2>/dev/null | tail -1)"; MAX_LOCK_WAITS="${MAX_LOCK_WAITS:-0}"

# Requests k6 gave up on can still be queued in the service, so wait until the amounts stop changing.
# Both accounts are read in one query, so they are from the same moment.
PREVIOUS_AMOUNTS=""
while true; do
  AMOUNTS="$(psql_query "SELECT string_agg(amount::text, ',' ORDER BY id) FROM accounts
                         WHERE name IN ('perf-sender-$RUN_ID', 'perf-receiver-$RUN_ID');")"
  [[ "$AMOUNTS" == "$PREVIOUS_AMOUNTS" ]] && break
  PREVIOUS_AMOUNTS="$AMOUNTS"
  sleep 3
done
SENDER_AMOUNT="${AMOUNTS%,*}"
RECEIVER_AMOUNT="${AMOUNTS#*,}"

# 6. is the money correct? No money may be created or lost.
TOTAL_AMOUNT=$((SENDER_AMOUNT + RECEIVER_AMOUNT))
SAVED_TRANSFERS=$((RECEIVER_AMOUNT / TRANSFER_AMOUNT))
UNCONFIRMED_TRANSFERS=$((SAVED_TRANSFERS - ACCEPTED))   # saved, but the client saw a failure or a timeout
if [[ "$TOTAL_AMOUNT" == "$INITIAL_AMOUNT" ]]; then
  MONEY="PASS"
else
  MONEY="FAIL"
fi

# 7. print and save
RESULT_FILE="$RESULTS_DIR/$(date +%Y-%m-%d_%H-%M)_${SCENARIO}_${USERS}-users.md"
mkdir -p "$RESULTS_DIR"
REPORT="# $SCENARIO, $USERS users

Date: $(date '+%Y-%m-%d %H:%M')

## Settings

| Setting | Value |
|---|---|
| Users at the same time | $USERS |
| Duration | $DURATION |
| Connection pool size | $POOL_SIZE |
| Money in sender at start | $INITIAL_AMOUNT |
| Money in each transfer | $TRANSFER_AMOUNT |

## Speed

| Measure | Value |
|---|---|
| Requests per second | $REQUESTS_PER_SECOND |
| Latency p50 (typical) | $P50 ms |
| Latency p95 | $P95 ms |
| Latency p99 | $P99 ms |
| Transfers accepted | $ACCEPTED |
| Transfers refused | $REFUSED |
| Failed requests | $FAILED_REQUESTS of $TOTAL_REQUESTS |

## Database

| Measure | Value |
|---|---|
| Most sessions waiting for a lock at once | $MAX_LOCK_WAITS |
| Deadlocks during the run | $DEADLOCKS |

## Is the money correct?

| Measure | Value |
|---|---|
| Sender at the end | $SENDER_AMOUNT |
| Receiver at the end | $RECEIVER_AMOUNT |
| Total at the start | $INITIAL_AMOUNT |
| Total at the end | $TOTAL_AMOUNT |
| Transfers saved | $SAVED_TRANSFERS |
| Saved but not confirmed to the client | $UNCONFIRMED_TRANSFERS |

Result: **$MONEY** (total at the end must equal total at the start)

## Conclusion

(write what you see here)
"
echo "$REPORT" >"$RESULT_FILE"
echo
echo "$REPORT" | sed -n '/^## Speed/,/^## Conclusion/p' | sed '$d'
echo "Saved: ${RESULT_FILE#$ROOT/}"

[[ "$MONEY" == "PASS" && "$DEADLOCKS" == "0" ]] || { echo "CHECK FAILED"; exit 2; }
