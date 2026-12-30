#!/usr/bin/env bash
# Runs the actual app against its own disposable database. Never reuse a running
# developer/prod backend or the shopping DB. All credentials are test-only.
set -euo pipefail
repo_root="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$repo_root"

for env_file in .env .env.local backend/.env backend/.env.local frontend/.env frontend/.env.local frontend/.env.development frontend/.env.development.local; do
  if [[ -e "$env_file" ]]; then
    echo "Refusing to use existing $env_file; run E2E from a clean isolated checkout." >&2
    exit 1
  fi
done
python3 - <<'PY'
import socket
for port in (13000, 18080, 55432):
    with socket.socket() as sock:
        sock.settimeout(1)
        if sock.connect_ex(("127.0.0.1", port)) == 0:
            raise SystemExit(f"Refusing to reuse existing fixture port {port}.")
PY

# A unique Compose project isolates fixture cleanup from every other project.
project="housework-e2e-$(date +%s)-$$"
compose_file="$repo_root/frontend/e2e/docker-compose.yml"
logs="$repo_root/frontend/e2e-fixture-logs"
mkdir -p "$logs"

# The compiled jar is mounted read-only in a disposable container alongside the
# real migrations at /app/db/migration (legacy runtime's deployment layout).
cd "$repo_root/backend"
./gradlew --no-daemon shadowJar -PdbUrl=jdbc:postgresql://127.0.0.1:1/e2e-build-forbidden -PdbUser=e2e_build_only -PdbPassword=e2e_build_only
jars=(build/libs/*-all.jar)
if [[ ${#jars[@]} -ne 1 || ! -f "${jars[0]}" ]]; then
  echo "Expected one backend shadowJar." >&2
  exit 1
fi
export E2E_JAR="$repo_root/backend/${jars[0]}"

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
export TZ=Asia/Tokyo

cleanup() {
  docker compose -f "$compose_file" -p "$project" logs --no-color > "$logs/backend.log" 2>&1 || true
  docker compose -f "$compose_file" -p "$project" down -v > "$logs/cleanup.log" 2>&1 || true
}
trap cleanup EXIT
docker compose -f "$compose_file" -p "$project" up -d --wait postgres
docker compose -f "$compose_file" -p "$project" up -d backend
for _ in {1..90}; do
  if [[ -z "$(docker compose -f "$compose_file" -p "$project" ps --status running -q backend)" ]]; then
    echo 'Fixture backend failed to start; see frontend/e2e-fixture-logs/backend.log' >&2
    docker compose -f "$compose_file" -p "$project" logs --no-color backend | tail -60 >&2
    exit 1
  fi
  if curl -fsS --noproxy '*' http://127.0.0.1:18080/health >/dev/null 2>&1; then
    break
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
