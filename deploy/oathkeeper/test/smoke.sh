#!/usr/bin/env bash
# Smoke test of deploy/oathkeeper/platform-backend.yaml against the pinned Ory images (Oathkeeper v26.2.0, Hydra v2.2.0,
# Keto v26.2.0 with the RADAR OPL from gateway-auth's test fixtures) and the delegate-api jar; MP, user-service and the
# other platform-backend services are stubs in smoke.py. Compose project kauth-t13-fix; host ports 47230-47239 on
# 127.0.0.1 only. Needs docker, java 17, python3, openssl.
# Usage: deploy/oathkeeper/test/smoke.sh   (SKIP_BUILD=1 reuses delegate-api/build/libs/app.jar)
# Stubs bind 127.0.0.1, which Docker Desktop's host-gateway reaches; on Linux run the stubs where host-gateway points.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../.." && pwd)
IMAGE=oryd/oathkeeper:v26.2.0
export SMOKE_TMP=$(mktemp -d)
export COMPOSE_PROJECT_NAME=kauth-t13-fix
COMPOSE=(docker compose -f "$SMOKE_TMP/compose.yml")
trap '"${COMPOSE[@]}" down -v >/dev/null 2>&1 || true; rm -rf "$SMOKE_TMP"' EXIT

cp "$HERE"/{compose.yml,keto.yml,oathkeeper.yml,smoke.py} "$SMOKE_TMP"/
cp "$ROOT/gateway-auth/src/testFixtures/resources/keto/radar.opl.ts" "$SMOKE_TMP"/
# The real rules, upstreams pointed at this host: delegate-api jar on 47230, user-service stub on 47238, the
# project/config/data-sources stub on 47239.
sed -e 's#http://delegate-api:8080#http://host.docker.internal:47230#' -e 's#http://user-service:8081#http://host.docker.internal:47238#' \
  -e 's#http://project-service:8082#http://host.docker.internal:47239#' -e 's#http://config-service:8083#http://host.docker.internal:47239#' \
  -e 's#http://data-sources-service:8084#http://host.docker.internal:47239#' \
  "$HERE/../platform-backend.yaml" > "$SMOKE_TMP/platform-backend.yaml"
# Throwaway id_token signing key (private JWKS), made by the same pinned image.
docker run --rm $IMAGE credentials generate --alg RS256 > "$SMOKE_TMP/mutator.jwks.json"
mkdir -p "$SMOKE_TMP/hydra-jwks" && echo '{"keys":[]}' > "$SMOKE_TMP/hydra-jwks/jwks.json"  # cold-start fallback (e2e tests it)

[ -n "${SKIP_BUILD:-}" ] || (cd "$ROOT" && ./gradlew :delegate-api:shadowJar --no-daemon -q)
export DELEGATE_JAR="$ROOT/delegate-api/build/libs/app.jar"
"${COMPOSE[@]}" up -d --quiet-pull
python3 -I "$SMOKE_TMP/smoke.py" || { "${COMPOSE[@]}" logs oathkeeper | tail -40; tail -40 "$SMOKE_TMP/delegate-api.log"; exit 1; }
