#!/usr/bin/env bash
# Full-stack e2e of delegate-api + user-service behind Oathkeeper (task 13): see compose.yml. Needs docker, java 17,
# python3. Compose project kauth-t13-fix, host ports 47230-47239 on 127.0.0.1. Everything is torn down on exit.
# Usage: deploy/oathkeeper/test/e2e/run.sh   (SKIP_BUILD=1 reuses the jars in */build/libs)
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
export E2E_TMP=$(mktemp -d)
export COMPOSE_PROJECT_NAME=kauth-t13-fix
export OPL="$ROOT/gateway-auth/src/testFixtures/resources/keto/radar.opl.ts"
export DELEGATE_JAR="$ROOT/delegate-api/build/libs/app.jar" USER_JAR="$ROOT/user-service/build/libs/app.jar"
export PROJECT_JAR="$ROOT/project-service/build/libs/app.jar" CONFIG_JAR="$ROOT/config-service/build/libs/config-service-1.0.0-all.jar"
export SOURCES_JAR="$ROOT/data-sources-service/build/libs/app.jar"
COMPOSE=(docker compose -f "$HERE/compose.yml")
trap '"${COMPOSE[@]}" down -v --remove-orphans >/dev/null 2>&1 || true; rm -rf "$E2E_TMP"' EXIT
docker run --rm oryd/oathkeeper:v26.2.0 credentials generate --alg RS256 > "$E2E_TMP/mutator.jwks.json"
mkdir -p "$E2E_TMP/hydra-jwks" && echo '{"keys":[]}' > "$E2E_TMP/hydra-jwks/jwks.json"
[ -n "${SKIP_BUILD:-}" ] || (cd "$ROOT" && ./gradlew :delegate-api:shadowJar :user-service:shadowJar :project-service:shadowJar :config-service:shadowJar :data-sources-service:shadowJar --no-daemon -q)
"${COMPOSE[@]}" up -d --quiet-pull
export COMPOSE_FILE_PATH="$HERE/compose.yml"
python3 -I "$HERE/e2e.py" || { "${COMPOSE[@]}" logs --tail 40 oathkeeper delegate-api user-service project-service config-service data-sources-service; exit 1; }
