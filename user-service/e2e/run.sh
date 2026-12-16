#!/usr/bin/env bash
# Real Ory chain test for user-service (Task 12): compose project kauth-t12-test (host ports 47121-47127), MP stub 47128,
# user-service jar on 47120. Usage: user-service/e2e/run.sh [scratch-dir]
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
export SCRATCH="${1:-$(mktemp -d)}/kauth-t12"; mkdir -p "$SCRATCH"
cp "$here"/{compose.yml,keto.yml,kratos.yml,identity.schema.json,oathkeeper.yml,rules.yml,e2e.py} "$SCRATCH"/
# The RADAR OPL shared by all tests (a copy of ManagementPortal radar-auth/src/main/resources/keto/radar.opl.ts).
cp "$here/../../gateway-auth/src/testFixtures/resources/keto/radar.opl.ts" "$SCRATCH"/
export COMPOSE_FILE="$SCRATCH/compose.yml"
export KEYS_DIR="$SCRATCH/keys"; mkdir -p "$KEYS_DIR"
docker run --rm oryd/oathkeeper:v26.2.0 credentials generate --alg RS256 > "$KEYS_DIR/mutator.jwks.json"
[ -n "${SKIP_BUILD:-}" ] || (cd "$here/../.." && ./gradlew :user-service:shadowJar --no-daemon -q)
export USER_SERVICE_JAR="$here/../build/libs/app.jar"
trap 'docker compose -f "$COMPOSE_FILE" down -v >/dev/null 2>&1' EXIT
docker compose -f "$COMPOSE_FILE" up -d
python3 -I "$SCRATCH/e2e.py"
