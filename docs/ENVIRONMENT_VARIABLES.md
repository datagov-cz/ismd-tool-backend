# Environment Variables

This document lists all environment variables for running the ISMD Tool Backend application.

## Spring Profiles

### `SPRING_PROFILES_ACTIVE`
- **Required**: No
- **Description**: Active Spring profile(s)
- **Default**: `local` (`spring.profiles.default=local`; `application.properties` always applies underneath)
- **Possible values**: `local`, `dev`, `test`, `production`
- **Example**: `SPRING_PROFILES_ACTIVE=local`

## Setting Environment Variables

### Local Development (Windows)
```cmd
set SPRING_PROFILES_ACTIVE=local
mvnw spring-boot:run
```

### Local Development (Linux/Mac)
```bash
export SPRING_PROFILES_ACTIVE=local
./mvnw spring-boot:run
```

### Docker
```yaml
# docker-compose.yml
services:
  ismd-backend:
    environment:
      - SPRING_PROFILES_ACTIVE=test
```

### Kubernetes
```yaml
# deployment.yaml
env:
  - name: SPRING_PROFILES_ACTIVE
    value: "production"
```

### Azure App Service
```bash
az webapp config appsettings set \
  --name ismd-tool-backend \
  --resource-group ismd-rg \
  --settings SPRING_PROFILES_ACTIVE=production
```

## Keycloak Configuration (Optional Override)

While Keycloak is primarily configured via `application-*.properties`, you can override settings via environment variables if needed:

### `KEYCLOAK_ISSUER_URI`
- **Required**: No
- **Default**: `http://localhost:8080/realms/ismd`
- **Description**: Keycloak realm issuer URI. The JWK Set URI is derived from it (`<issuer>/protocol/openid-connect/certs`).
- **Example**: `https://keycloak.dia.gov.cz/realms/ismd`

### `KEYCLOAK_CLIENT_ID` / `KEYCLOAK_CLIENT_SECRET`
- **Required**: No (the local profile sets its own values)
- **Default**: `ismd-backend` / none
- **Description**: OAuth2 client registration used for the browser login flow

## Database Configuration

The `dev`, `test` and `production` profiles read the datasource from environment variables; the
`local` profile uses `jdbc:postgresql://localhost:5432/ismd_tool_db` with the compose credentials.

| Variable | Description |
|----------|-------------|
| `POSTGRES_URL` | JDBC URL, e.g. `jdbc:postgresql://db-server:5432/ismd_tool_db` |
| `POSTGRES_USER` | Database username |
| `POSTGRES_PASSWORD` | Database password |

## Fuseki Connection

| Variable | Default | Description |
|----------|---------|-------------|
| `FUSEKI_URL` | none (`local`: `http://localhost:3030/ismd-tool-dataset`) | Dataset URL; required by `dev`, `test`, `production`. |
| `FUSEKI_REQUEST_TIMEOUT_MS` | `30000` | Longest wait for response headers. |
| `FUSEKI_BODY_IDLE_TIMEOUT_MS` | `30000` | Longest silence while a response body streams. |

## Fuseki Authentication (Optional)

| Variable | Default | Description |
|----------|---------|-------------|
| `FUSEKI_USERNAME` | empty | Basic-auth user for Fuseki. |
| `FUSEKI_PASSWORD` | empty | Its password. Set both or neither; one without the other fails startup. |

Both empty sends no credentials, which is what the open local Fuseki expects. When set, the
credentials answer Fuseki's 401 challenge, so they can be configured before Fuseki starts enforcing
them. Deployed values come from Key Vault through Terraform. Only the Fuseki client uses them;
NKD, RPP and e-Sbírka don't.

A wrong or missing password doesn't stop startup: Fuseki calls fail with
`Fuseki HTTP error (status 401)` in the log, and monitoring alerts on that line.

### Fuseki image side

The Fuseki image (`docker/fuseki/`) reads the same variable names through
`fuseki-entrypoint.sh`, which writes `run/shiro.ini` before starting Fuseki:

| Variable | Default | Description |
|----------|---------|-------------|
| `FUSEKI_USERNAME` / `FUSEKI_PASSWORD` | empty | Set both to enforce Basic auth on everything except `/$/ping`. Allowed characters: `A-Z a-z 0-9 _ -`. |
| `FUSEKI_AUTH_REQUIRED` | `false` | `true` makes the container refuse to start without credentials. Deployed environments set it, so a missing secret fails closed. |
| `FUSEKI_LOCK_WAIT_SECONDS` | `600` | How long `fuseki-supervise.sh` keeps retrying while the previous revision still holds the TDB2 lock. |
| `FUSEKI_LOCK_RETRY_SECONDS` | `10` | Delay between those retries. |
| `FUSEKI_START_WAIT_SECONDS` | `1800` | Longest wait for the dataset to come up once the lock is taken. |
| `FUSEKI_HEALTH_PORT` | `3031` | Port of the readiness endpoint served by `fuseki-health.sh`. |

Neither set (local compose) keeps Fuseki open, as before. `/$/` admin paths stay localhost-only.

## Rate Limiting (Optional)

| Variable | Default | Description |
|----------|---------|-------------|
| `RATE_LIMIT_MODE` | `OFF` | `OFF`, `LOG` or `ENFORCE`. |
| `RATE_LIMIT_TRUSTED_PROXIES` | private and loopback ranges | Proxies skipped in `X-Forwarded-For`; replaces the default. |
| `RATE_LIMIT_ESBIRKA_PER_MINUTE` | `60` | Per-caller budget for `/api/eli/**`. |
| `RATE_LIMIT_RESOLVE_PER_MINUTE` | `30` | Per-caller budget for `/api/ontology/concepts/resolve`. |
| `RATE_LIMIT_SEARCH_PER_MINUTE` | `120` | Per-caller budget for search, NKD, NKOD and RPP search. |

Any other `rate-limit.*` setting, including new endpoint groups, is set as `RATELIMIT_…` (for example
`RATELIMIT_GROUPS_UPLOAD_PATHS`). How to switch it on, change the groups, and what to change when nginx is
retired: [RATE_LIMITING.md](RATE_LIMITING.md).

## PG ↔ TDB2 Consistency: Outbox & Reconciler

Two opt-in mechanisms keep the Postgres metadata and the TDB2/Fuseki RDF in sync. Both are
**disabled by default**, so these variables only matter once you enable them per environment. Full
documentation: [`PG_TDB2_CONSISTENCY.md`](./PG_TDB2_CONSISTENCY.md) (Czech:
[`PG_TDB2_CONSISTENCY_CS.md`](./PG_TDB2_CONSISTENCY_CS.md)).

### Outbox (write-path durability)

| Variable | Default | Description |
|----------|---------|-------------|
| `OUTBOX_RELAY_CRON` | `*/10 * * * * *` | Backstop relay drain schedule (Spring 6-field cron). |
| `OUTBOX_MAX_ATTEMPTS` | `10` | Apply attempts before a row is marked FAILED. |
| `OUTBOX_BATCH_SIZE` | `100` | Max rows claimed per relay drain pass. |
| `OUTBOX_DONE_RETENTION` | `P30D` | Retention for DONE rows (ISO-8601 duration) before pruning. |
| `OUTBOX_PRUNE_CRON` | `0 30 3 * * *` | DONE-row prune schedule (Spring 6-field cron). |

### Reconciler (consistency detection)

| Variable | Default | Description |
|----------|---------|-------------|
| `RECONCILER_ENABLED` | `true` (`false` in the local profile) | Master switch for the **scheduled** run. The admin endpoint works regardless. |
| `RECONCILER_CRON` | `0 0 3 * * *` | Scheduled-run schedule (Spring 6-field cron). |
| `RECONCILER_MAX_CONCEPTS` | `200000` | Safety cap: abort a run rather than OOM if PG concept rows exceed this. `0` = unlimited. |

### Related — connection pool

| Variable | Default | Description |
|----------|---------|-------------|
| `HIKARI_MAX_POOL_SIZE` | `20` | Max Hikari pool size (dev/production). The outbox after-commit nudge briefly holds ~2 connections per writer, so size with headroom. |

## ISMD AI

| Variable | Default | Description |
|----------|---------|-------------|
| `ISMD_AI_SERVICE_URL` | `http://ismd-ai:8080` | Suggestion service base URL. |
| `ISMD_AI_SUGGESTION_COUNT` | `5` | Suggestions requested per job. |
| `ISMD_AI_MAX_JOB_IDS` | `100` | Maximum number of `jobIds` accepted in one suggestion-jobs request. |
| `ISMD_AI_MAX_KNOWN_CONCEPTUAL_MODEL_SLUGS` | `10` | Maximum known conceptual-model slugs sent per request. |
| `ISMD_AI_CONNECT_TIMEOUT` / `ISMD_AI_READ_TIMEOUT` | `5s` / `15s` | HTTP timeouts. |

## External Services

| Variable | Default | Description |
|----------|---------|-------------|
| `VALIDATION_SERVICE_URL` | `http://ismd-validator-backend:8080/validujeme` (`local`: `http://localhost:8082/validujeme`) | Validator backend. |
| `NKD_SPARQL_ENDPOINT` | `https://data.gov.cz/slovn%C3%ADky/sparql` (`local`: pod-develop) | NKD vocabularies endpoint. |
| `NKD_MAX_CONCURRENT_REQUESTS` | `12` | Bulkhead on in-flight NKD queries. |
| `NKOD_SPARQL_ENDPOINT` | `https://data.gov.cz/sparql` (`local`/`dev`: pod-develop, `test`: pod-test) | NKOD catalogue endpoint — a different dataset from NKD. |
| `NKOD_MAX_CONCURRENT_REQUESTS` | `4` | Bulkhead on in-flight NKOD queries. |

### e-Sbírka (ELI)

| Variable | Default | Description |
|----------|---------|-------------|
| `ESBIRKA_PROVIDER` | `rest` (`local`: `sparql`) | `rest` uses the e-Sbírka REST API, `sparql` the open-data SPARQL endpoint. Local defaults to `sparql`: the only REST key is the production one and every environment shares its rate limit. |
| `ESBIRKA_API_KEY` | empty | Sent as `esel-api-access-key`. Blank with `rest`: startup WARN and `/api/eli/*` answers 503. |
| `ESBIRKA_API_BASE_URL` | `https://api.e-sbirka.gov.cz` | REST API base URL. |
| `ESBIRKA_MIN_SPACING_MS` | `40` | Minimum spacing between REST calls (the upstream edge rejects bursts). |
| `ESBIRKA_MAX_IN_FLIGHT` | `4` | Concurrent REST calls. |
| `ESBIRKA_MAX_SLOT_WAIT_MS` | `30000` | Longest wait for a free call slot. |
| `ESBIRKA_CACHE_BUDGET_MB` | `64` | Heap budget of the whole-version content caches. |
| `ESBIRKA_SUBTREE_CACHE_BUDGET_MB` | `32` | Heap budget of the subtree HTML cache behind `/resolve`. |
| `ESBIRKA_MAX_CONCURRENT_REQUESTS` | `8` | Bulkhead on in-flight SPARQL queries (`sparql` provider). |

## Search

| Variable | Default | Description |
|----------|---------|-------------|
| `SEARCH_MIN_QUERY_LENGTH` | `3` | Shortest accepted query. |
| `SEARCH_MAX_LIMIT` | `100` | Largest accepted `limit`. |
| `SEARCH_SOURCE_TIMEOUT_MS` | `10000` | Per-source timeout. |
| `SEARCH_FUSEKI_TIMEOUT_MS` | `10000` | Fuseki search timeout. |

## Open-Data Publication

See [`DATA_EXPORT.md`](./DATA_EXPORT.md).

| Variable | Default | Description |
|----------|---------|-------------|
| `PUBLICATION_INCLUDE_DRAFTS` | `true` | Include draft vocabularies. |
| `PUBLICATION_RETAIN_FILES` | `30` | Newest publications that keep their file content (at least 1). |
| `PUBLICATION_DOWNLOAD_PARALLELISM` | `4` | Vocabularies downloaded at once (at least 1). |
| `PUBLICATION_IRI_BASE` | `https://data.dia.gov.cz/zdroj/ismd/` | Base for minted IRIs; fixed once published. |
| `PUBLICATION_CONTEXT_URL` | GitHub Pages draft context (`local`/`dev`/`test`: jsDelivr, pinned commit) | JSON-LD context URL; blank fails the run. |

## Other

| Variable | Default | Description |
|----------|---------|-------------|
| `CORS_ALLOWED_ORIGINS` | empty | Comma-separated allowed origins; the `local` profile adds the developer-machine origins. |
| `SERVER_SERVLET_CONTEXT_PATH` | `/popisujeme` | Servlet context path. |
| `MAX_UPLOAD_SIZE` | `10MB` | Multipart file and request size limit. |
| `SCHEDULING_POOL_SIZE` | `4` | Threads shared by `@Scheduled` jobs. |
| `RDF_MIGRATION_ENABLED` | `true` | Applies `db/rdf-changelog` migrations at startup; a failure fails startup. |
| `RDF_MIGRATION_UPDATE_TIMEOUT` | `PT30M` | Timeout of one RDF migration update. |

## Security Best Practices

1. ⚠️ **NEVER commit environment variable values to git**
2. ⚠️ **Use secret management systems** (Azure Key Vault, AWS Secrets Manager, etc.)
3. ⚠️ **Use different credentials** for each environment (local, dev, test, production)
4. ✅ **Document** which variables are required for each environment
5. ✅ **Use strong passwords** for production databases
6. ✅ **Rotate credentials regularly** in production

## CAAIS Identity Provider Configuration

Keycloak uses CAAIS as an external Identity Provider (IdP). The integration uses mTLS (mutual TLS) via an nginx proxy for token exchange.

### Required Variable

| Variable | Description | Required |
|----------|-------------|----------|
| `CAAIS_CLIENT_ID` | OAuth2 client ID registered with CAAIS | Yes |

### Setup

1. Copy `.env.example` to `.env`
2. Set your CAAIS client ID in `.env`:
   ```
   CAAIS_CLIENT_ID=your-actual-client-id
   ```

### Certificate Setup

CAAIS uses mTLS for authentication (no client secret). Place your certificates in:
- `docker/keycloak/secrets/certifikate.crt` - Client certificate from CAAIS
- `docker/keycloak/secrets/private.key` - Your private key

These files are gitignored for security.

### Architecture

The mTLS authentication is handled by the `nginx-mtls` service, which proxies token requests to CAAIS with the client certificate. CAAIS endpoints are configured in `docker/keycloak/ismd-realm.json`.

For detailed setup instructions, see `KEYCLOAK_SETUP.md`.
