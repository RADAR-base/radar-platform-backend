# gateway-auth

Authentication and authorization for platform-backend services behind Ory Oathkeeper, without radar-auth.
Oathkeeper authenticates the caller's Hydra token and forwards an RS256 `id_token` (its `id_token` mutator);
the service verifies that token and asks Ory Keto directly.

## Use

```kotlin
val verifier = IdTokenVerifier(config.gateway.jwksUrl, config.gateway.issuer, config.gateway.audience)
resourceConfig.register(GatewayAuthFilter(verifier, setOf("GET /health", "GET /projects/{name}/status")))

val keto = KetoChecker(config.keto.readUrl) // one per service; close() on shutdown
// in a resource:
val identity = request.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity
keto.require(Namespaces.PROJECT, projectName, Permits.PROJECT_READ, identity) // 403 deny, 503 Keto error
```

Config keys per service: `gateway.jwksUrl`, `gateway.issuer`, `gateway.audience`, `keto.readUrl`.

## Rules

- **id_token**: RS256 only; `iss`, `aud` and `exp` required; 10 s clock leeway. JWKS fetch times out after
  1 s connect / 2 s read, keys are cached for 10 minutes, unknown `kid`s trigger at most 10 fetches a minute.
  Any failure is a 401.
- **Caller** (`GatewayIdentity`):
  - `user_name` present: it is the Keto subject id (the MP login). A `user_name` that is not a non-blank
    string is a 401.
  - No `user_name`, `client_id == sub`: a client-credentials service, `isService = true`, Keto subject id
    `client:<client_id>` (cannot collide with an MP login).
  - Otherwise: Keto subject id is `sub`, `isService = false`. Hydra puts `client_id` in every token, so its
    presence alone never makes a service.
- **Public paths**: each entry is `"<METHOD> <path>"`, relative to the application root; `{name}` matches one
  non-empty segment. Only the listed method is public: list health probes (`GET /health`) and CORS preflight
  (`OPTIONS ...`) explicitly if they reach the service without an id_token. Paths are matched encoded, and a
  path containing `%2F` or `%5C` (any case) is refused with 400. The filter is pre-matching, so unknown paths
  are 401.
- **Keto**: `POST {readUrl}/relation-tuples/check/openapi` with `subject_id`. Only a JSON boolean `allowed`
  counts; any error status, timeout (1 s connect / 2 s request) or malformed answer is a 503, never an allow.
  Logs carry ids only; a subject containing `@` is logged as `<redacted>`.

## Oathkeeper rule notes

The `id_token` mutator should forward `user_name` only when set and `client_id` only for client-credentials
tokens, guarded with `{{ if }}` and `toJson` (see `e2e/rules.yml`). An unguarded `{{ print .Extra.user_name }}`
renders a placeholder string that would be taken as a login. The mutator's signing key must be RS256.
Key rotation: publish the new key alongside the old one in the mutator JWKS and restart Oathkeeper (v26.2.0
reads the file at start only); services pick up the new `kid` on first use.

## Tests

- `./gradlew :gateway-auth:test`: unit tests with a local JWKS, Jersey on Grizzly, and Keto `v26.2.0` in
  Testcontainers.
- `gateway-auth/e2e/run.sh`: the real chain (Hydra, Oathkeeper, Keto in compose project `kauth-t11-test`, host
  ports 47110-47116), running `OryChainE2ETest` with `ORY_E2E=1`.
