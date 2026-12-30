#!/usr/bin/env bash
# Dedicated Docker-only runtime smoke: synthetic PostgreSQL, no public ports, no internet from app containers.
# Run from backend: bash scripts/runtime-smoke.sh. No real credentials/remote services are used.
set -euo pipefail
suffix="$$-$RANDOM-${GITHUB_RUN_ATTEMPT:-local}"
network="housework-runtime-smoke-$suffix"
image="housework-runtime-smoke:$suffix"
db="housework-runtime-db-$suffix"
api="housework-runtime-api-$suffix"
worker="housework-runtime-worker-$suffix"
job="housework-runtime-job-$suffix"
cleanup() {
  docker rm -f "$api" "$worker" "$job" "$db" >/dev/null 2>&1 || true
  docker network rm "$network" >/dev/null 2>&1 || true
  docker image rm "$image" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker build --tag "$image" .
docker network create --internal "$network" >/dev/null
docker run -d --name "$db" --network "$network" \
  -e POSTGRES_DB=runtime_smoke -e POSTGRES_USER=runtime_owner \
  -e POSTGRES_PASSWORD=runtime-owner-smoke-password postgres:17-alpine >/dev/null
ready=false
for _ in $(seq 1 45); do
  if docker exec "$db" pg_isready -h 127.0.0.1 -U runtime_owner -d runtime_smoke >/dev/null 2>&1; then
    ready=true
    break
  fi
  sleep 1
done
test "$ready" = true

# CI supplies ephemeral EC keys; if run locally, generate the same kind of synthetic pair.
if [[ -z "${VAPID_PUBLIC_KEY:-}" || -z "${VAPID_PRIVATE_KEY:-}" ]]; then
  mapfile -t keys < <(node <<'JS'
const { createECDH } = require('node:crypto')
const ecdh = createECDH('prime256v1')
ecdh.generateKeys()
const privateKey = ecdh.getPrivateKey()
const padded = Buffer.concat([Buffer.alloc(32 - privateKey.length), privateKey])
console.log(ecdh.getPublicKey().toString('base64url'))
console.log(padded.toString('base64url'))
JS
)
  test "${#keys[@]}" -eq 2
  export VAPID_PUBLIC_KEY="${keys[0]}"
  export VAPID_PRIVATE_KEY="${keys[1]}"
fi
export VAPID_SUBJECT=mailto:runtime-smoke@example.invalid
export MAIL_PROVIDER=logging
export JWT_SECRET=runtime-smoke-test-signing-key-no-real-credentials
common=(
  --network "$network"
  -e "JDBC_DATABASE_URL=jdbc:postgresql://$db:5432/runtime_smoke"
  -e PGUSER=runtime_owner -e PGPASSWORD=runtime-owner-smoke-password
  -e APP_PGUSER=housework_app -e APP_PGPASSWORD=runtime-app-smoke-password
  -e MAIL_PROVIDER -e JWT_SECRET -e VAPID_PUBLIC_KEY -e VAPID_PRIVATE_KEY -e VAPID_SUBJECT
)

# Fake API queue configuration is validated, but no application request below creates a task.
queue_test=(
  -e OUTBOX_TASK_QUEUE=projects/ci-runtime-smoke/locations/asia-northeast1/queues/housework-outbox-relay
  -e OUTBOX_RELAY_URI=https://relay.example.invalid
  -e OUTBOX_TASK_INVOKER_EMAIL=runtime-smoke@example.iam.gserviceaccount.com
)

sql() {
  docker exec "$db" psql -v ON_ERROR_STOP=1 -At -U runtime_owner -d runtime_smoke -c "$1"
}
expect_startup_failure() {
  local rc=0
  timeout 60s docker run --rm --name "$job" "${common[@]}" "$@" "$image" || rc=$?
  # 124 timeout, 125 Docker unavailable, etc. are not successful negative tests.
  test "$rc" -eq 1
}

# API startup must not create an empty schema. Migration Job is the only startup that applies migrations.
expect_startup_failure -e APP_RUNTIME_MODE=api "${queue_test[@]}"
test "$(sql "SELECT to_regclass('public.flyway_schema_history') IS NULL;")" = t

# Migration-only process must ignore PORT entirely, exit successfully, and create the latest schema.
timeout 120s docker run --rm --name "$job" "${common[@]}" -e APP_RUNTIME_MODE=migrate -e PORT=not-a-port "$image"
test "$(sql "SELECT to_regclass('public.tenants') IS NOT NULL;")" = t
test "$(sql "SELECT to_regclass('public.scheduled_notification_deliveries') IS NOT NULL;")" = t
# Newly migrated schema must still refuse API startup with no queue configuration.
expect_startup_failure -e APP_RUNTIME_MODE=api
history_before="$(sql 'SELECT count(*) FROM public.flyway_schema_history WHERE success;')"
test "$history_before" -gt 0

# A genuine migration failure must return non-zero instead of opening a listener or pretending success.
expect_startup_failure -e APP_RUNTIME_MODE=migrate -e PGPASSWORD=wrong-test-password

assert_http() {
  local name="$1" port="$2" method="$3" path="$4" expected="$5"
  local response status
  response="$(docker exec "$name" wget -S -O /dev/null --timeout=3 --tries=1 --method="$method" "http://127.0.0.1:$port$path" 2>&1 || true)"
  status="$(awk '/HTTP\/[0-9.]+ [0-9][0-9][0-9]/ {status=$2} END {print status}' <<< "$response")"
  if [[ "$status" != "$expected" ]]; then
    echo "$name $method $path expected=$expected actual=${status:-unreachable}" >&2
    return 1
  fi
}
wait_health() {
  local name="$1" port="$2"
  for _ in $(seq 1 60); do
    if docker exec "$name" wget -q -O /dev/null --timeout=2 --tries=1 "http://127.0.0.1:$port/health" 2>/dev/null; then
      return
    fi
    if [[ "$(docker inspect --format '{{.State.Running}}' "$name")" != true ]]; then
      docker logs "$name" >&2
      return 1
    fi
    sleep 1
  done
  docker logs "$name" >&2
  return 1
}
stop_gracefully() {
  local name="$1" exit_code
  docker stop --time 10 "$name" >/dev/null
  exit_code="$(docker inspect --format '{{.State.ExitCode}}' "$name")"
  # SIGTERM exit 143 or orderly exit 0 are allowed. SIGKILL/ECC timeout 137 is not.
  if [[ "$exit_code" != 0 && "$exit_code" != 143 ]]; then
    docker logs "$name" >&2
    echo "Runtime did not shut down within the Cloud Run SIGTERM budget: exit=$exit_code" >&2
    return 1
  fi
  docker rm "$name" >/dev/null
}

docker run -d --name "$api" "${common[@]}" "${queue_test[@]}" -e APP_RUNTIME_MODE=api -e PORT=18080 "$image" >/dev/null
wait_health "$api" 18080
assert_http "$api" 18080 GET /health 200
assert_http "$api" 18080 GET /api/member 401
assert_http "$api" 18080 POST /internal/jobs/outbox-relay 404
assert_http "$api" 18080 POST /internal/events/pubsub 404
stop_gracefully "$api"

for role in scheduler relay events; do
  docker run -d --name "$worker" "${common[@]}" -e APP_RUNTIME_MODE=worker \
    -e "APP_WORKER_ROLE=$role" -e PORT=18081 -e PUBSUB_ENABLED=true -e PUBSUB_PROJECT_ID=ci-runtime-smoke "$image" >/dev/null
  wait_health "$worker" 18081
  assert_http "$worker" 18081 GET /health 200
  assert_http "$worker" 18081 GET /api/member 404
  assert_http "$worker" 18081 POST /api/auth/login 404
  case "$role" in
    scheduler)
      assert_http "$worker" 18081 POST /internal/events/pubsub 404
      assert_http "$worker" 18081 POST /internal/jobs/daily-generation 400
      assert_http "$worker" 18081 POST /internal/jobs/outbox-relay 404 ;;
    relay)
      assert_http "$worker" 18081 POST /internal/jobs/daily-generation 404
      assert_http "$worker" 18081 POST /internal/events/pubsub 404
      # Empty synthetic outbox => successful bounded fallback, no Publisher/network access.
      assert_http "$worker" 18081 POST /internal/jobs/outbox-relay 204 ;;
    events)
      assert_http "$worker" 18081 POST /internal/jobs/daily-generation 404
      assert_http "$worker" 18081 POST /internal/jobs/outbox-relay 404
      # Actual callback and Guice binding; an empty push is invalid and must not ACK.
      assert_http "$worker" 18081 POST /internal/events/pubsub 400 ;;
  esac
  stop_gracefully "$worker"
done

test "$(sql 'SELECT count(*) FROM public.flyway_schema_history WHERE success;')" = "$history_before"
echo 'Runtime Docker smoke PASS: dedicated migrate, pending-schema rejection, API/worker route boundary, PORT, SIGTERM, validation-only startup.'
