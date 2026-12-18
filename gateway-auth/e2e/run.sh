#!/usr/bin/env bash
# Real Ory chain test for gateway-auth: Hydra + Oathkeeper + Keto in compose project kauth-t11-test
# (host ports 47110-47116), Jersey app in the test JVM on 47110. Keto loads the shared OPL from
# src/testFixtures/resources/keto/radar.opl.ts. Usage: gateway-auth/e2e/run.sh
set -euo pipefail
cd "$(dirname "$0")"
export KEYS_DIR="$(mktemp -d)"
docker run --rm oryd/oathkeeper:v26.2.0 credentials generate --alg RS256 > "$KEYS_DIR/mutator.jwks.json"
trap 'docker compose down -v >/dev/null 2>&1; rm -rf "$KEYS_DIR"' EXIT
docker compose up -d
(cd ../.. && ORY_E2E=1 ./gradlew :gateway-auth:test --tests '*OryChainE2ETest*' -i --rerun-tasks)
