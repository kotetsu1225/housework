#!/usr/bin/env bash
# Runs the actual app against its own disposable database. Never reuse a running
# developer/prod backend or the shopping DB. All credentials are test-only.
set -euo pipefail
repo_root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$repo_root"

for env_file in backend/.env backend/.env.local frontend/.env frontend/.env.local frontend/.env.development frontend/.env.development.local; do
  if [[ -e "$env_file" ]]; then
    echo "Refusing to use existing $env_file; run E2E from a clean isolated checkout." >&2
    exit 1
  fi
done

# A unique Compose project isolates fixture cleanup from every other project.
project="housework-e2e-$(date +%s)-$$"
compose_file="$repo_root/frontend/e2e/docker-compose.yml"
logs="$repo_root/frontend/e2e-fixture-logs"
mkdir -p "$logs"
backend_pid=''
cleanup() {
  if [[ -n "$backend_pid" ]]; then
    kill "$backend_pid" 2>/dev/null || true
    wait "$backend_pid" 2>/dev/null || true
  fi
  docker compose -f "$compose_file" -p "$project" down -v > "$logs/cleanup.log" 2>&1 || true
}
trap cleanup EXIT

for port in 13000 18080 55432; do
  if bash -c "echo > /dev/tcp/127.0.0.1/$port" 2>/dev/null; then
    echo "Refusing to reuse existing fixture port $port." >&2
    exit 1
  fi
done

docker compose -f "$compose_file" -p "$project" up -d --wait
export JDBC_DATABASE_URL='jdbc:postgresql://127.0.0.1:55432/housework_e2e'
export PGUSER=housework_e2e
export PGPASSWORD=housework_e2e_owner_password
export APP_PGUSER=housework_app
export APP_PGPASSWORD=housework_e2e_app_password
export APP_RUNTIME_MODE=legacy
export PORT=18080
export TZ=Asia/Tokyo
export JWT_SECRET=housework-e2e-only-never-production-signing-key-2026
export MAIL_PROVIDER=logging
export PUBSUB_ENABLED=false
export CORS_ALLOWED_ORIGINS=http://127.0.0.1:13000
unset GOOGLE_CREDENTIALS_JSON GOOGLE_APPLICATION_CREDENTIALS PUBSUB_EMULATOR_HOST || true
read -r VAPID_PUBLIC_KEY VAPID_PRIVATE_KEY < <(node <<'JS'
const { createECDH } = require('node:crypto')
const ecdh = createECDH('prime256v1')
ecdh.generateKeys()
const privateKey = ecdh.getPrivateKey()
const padded = Buffer.concat([Buffer.alloc(32 - privateKey.length), privateKey])
console.log(ecdh.getPublicKey().toString('base64url'), padded.toString('base64url'))
JS
)
export VAPID_PUBLIC_KEY VAPID_PRIVATE_KEY
export VAPID_SUBJECT=mailto:e2e-only@example.invalid

cd "$repo_root/backend"
./gradlew --no-daemon shadowJar
jars=(build/libs/*-all.jar)
if [[ ${#jars[@]} -ne 1 || ! -f "${jars[0]}" ]]; then
  echo "Expected one backend shadowJar." >&2
  exit 1
fi
java -Duser.timezone=Asia/Tokyo -jar "${jars[0]}" > "$logs/backend.log" 2>&1 &
backend_pid=$!
for _ in {1..90}; do
  if curl -fsS --noproxy '*' http://127.0.0.1:18080/health >/dev/null; then
    break
  fi
  if ! kill -0 "$backend_pid" 2>/dev/null; then
    echo 'Fixture backend failed to start; see frontend/e2e-fixture-logs/backend.log' >&2
    tail -60 "$logs/backend.log" >&2
    exit 1
  fi
  sleep 1
done
curl -fsS --noproxy '*' http://127.0.0.1:18080/health >/dev/null

export VITE_API_URL=''
export E2E_BASE_URL=http://127.0.0.1:13000
export E2E_BACKEND_URL=http://127.0.0.1:18080
cd "$repo_root/frontend"
npm run test:e2e
python3 e2e/verify-report.py e2e-results/junit.xml
