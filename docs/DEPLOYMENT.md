# Render + Supabase deployment

## Prerequisites

- The implementation is committed/pushed to `meta-hackers/fairbuy` on the branch you intend to deploy. Local changes alone are not visible to Render.
- A Render account connected to that GitHub repository, with permission to create resources.
- Access to Render **My Workspace** and the Supabase `fairbuy` project. The app does not use Supabase Auth or the browser Data API.
- A Meta Model API key from [dev.meta.ai](https://dev.meta.ai) with billing, access to the configured model (`muse-spark-1.3-contributor`), the Responses API (search grounding) and structured output. Pay-as-you-go Contributor mode is lower cost in exchange for Meta possibly using submitted content to train its models.

## Blueprint sync and direct Discovery configuration

The root `render.yaml` declares infrastructure and synchronized settings. `DISCOVERY_MODEL` uses `sync: false`: set it directly to `muse-spark-1.3-contributor` on the existing Render service. `SELLER_SEARCH_MODEL` is declared as `muse-spark-1.3-contributor` in the Blueprint. The application also retains that default if the variable is missing. Blueprint syncs preserve secret values.

The previous Blueprint `exs-dbjgfmmtlv9c73d5gjng` was disconnected. Restoring YAML alone does not reconnect it. First push the updated YAML: the old repository version pins a different Discovery model and must not be synced. Then use the Render Dashboard to create a Blueprint that **adopts the existing service**, enable Auto Sync, and review its plan before approval. The public API does not expose Blueprint creation/reconnection. Verify the target is `srv-dbjgia67bikc73fd27tg`, not a suffixed duplicate; do not approve new services or databases. Record the new Blueprint ID after adoption.

| Resource | Location | Configuration |
|---|---|---|
| Render workspace `My Workspace` | `tea-db0m51s9v7es73c21lf0` | Active deployment; select explicitly in the Dashboard/API |
| Render project / environment | `fairbuy` / `production` | Preserve the existing grouping |
| Render web service `fairbuy` | Virginia, `srv-dbjgia67bikc73fd27tg` | Free plan, one instance; https://fairbuy.onrender.com |
| Supabase project `fairbuy` | `ekhurxapawdqcaqvqrwu`, Ireland (`eu-west-1`) | Database `postgres`, private schema `fairbuy` |

Do not provision a Render PostgreSQL instance. Supabase resources are managed separately. A Render project name does **not** select its workspace; select the workspace explicitly.

Do not move the web service to Frankfurt/EU for Meta calls: in testing, Meta Model API returned `404 model_not_found` for both `muse-spark-1.3-contributor` and `muse-spark-1.3` from Frankfurt, while the same key worked from Switzerland and from Render Virginia.

### Configure the existing service

1. In the Render Dashboard, select **My Workspace → fairbuy → production → fairbuy**, or open the [existing service](https://dashboard.render.com/web/srv-dbjgia67bikc73fd27tg). The separate workspace named `fairbuy` is not the active deployment target.
2. In **Settings**, preserve repository `https://github.com/meta-hackers/fairbuy`, branch `main`, Virginia, Free plan and one instance. Set auto-deploy to **After CI Checks Pass** (`checksPass`). Do not recreate the service.
3. The service uses the **Docker** runtime with the repo `Dockerfile.native` (declared in `render.yaml`): a Node stage builds `frontend/dist`, a GraalVM Community 25 stage compiles the Spring Boot 4.2.0 backend to a native executable (`./mvnw -Pnative native:compile`), and a slim Debian 13 runtime stage runs the binary directly — no JVM — serving the API, frontend and backoffice from one port. Set **Health Check Path** to `/healthz`. Leave the root directory empty and do not set a pre-deploy command. When the Blueprint syncs, the old Node build/start commands are replaced by the Dockerfile settings. If the Blueprint is not connected, change **Dockerfile Path** in Settings to `./Dockerfile.native` (same service ID and secrets) and deploy once manually. The previous JVM image remains in `./Dockerfile` as the rollback path: point `dockerfilePath` back to `./Dockerfile` to revert.
4. In **Environment**, preserve all existing secrets and set `DISCOVERY_MODEL=muse-spark-1.3-contributor`. `SELLER_SEARCH_MODEL=muse-spark-1.3-contributor` and the other declared values are synchronized from `render.yaml`; manual changes to those values can be overwritten by sync. Update individual keys rather than replacing the whole environment. Never set `PORT` manually; Render injects it.
5. Configure Supabase as below if needed. Preserve `DATABASE_URL`, `MODEL_API_KEY`, `CLOUDFLARE_ACCOUNT_ID`, `CLOUDFLARE_API_TOKEN`, `BRAVE_API_KEY`, `APP_ACCESS_TOKEN` and `BACKOFFICE_ADMINS` privately in Render, never Git. Recreating a service does **not** copy its secrets. A missing `DATABASE_URL` prevents production startup.
6. Deploy to apply environment changes. Verify the service still belongs to workspace `tea-db0m51s9v7es73c21lf0`, then check both https://fairbuy.onrender.com/healthz and https://fairbuy.onrender.com/health. Local code changes require a commit/push before Render can deploy them; changing Render settings does not deploy your local worktree.
7. Smoke-test live Ask → Configure → Discovery → Learn → Buy using a small request. Check clickable citations and the live/preview banner. Confirm that prices/charges/stock not found in evidence remain unknown. Watch API billing/latency.

Free web services do not support a pre-deploy command. The Java app listens first, then initializes the schema with retry: `/healthz` is liveness and `/health` is database readiness; neither verifies paid AI access. `npm run db:migrate` remains available for explicit maintenance runs (JVM mode). Without a valid `MODEL_API_KEY`, the app serves setup guidance and never substitutes demo results. `APP_ACCESS_TOKEN` is the fixed app password, not a per-user account. Changing the existing service from the Node runtime to Docker is a Settings change on the same service (same ID/secrets); verify the Blueprint sync target before approving it.

### GraalVM native build on Render

- **Build resources.** Builds do not run on the service instance: Render's Starter pipeline tier gives the Docker build 2 CPU / 8 GB RAM and a 120-minute timeout regardless of the free runtime plan, and the native-image heap is capped (`-J-Xmx6g`, plus `MAVEN_OPTS=-Xmx1g`) to fit it. Expect the first native build to take noticeably longer than the JVM build (tens of minutes on the 2-CPU pipeline; the analysis and compilation phases dominate, peak builder heap measured ~5 GB). Subsequent builds reuse the layer cache for the warmed Maven dependencies and the frontend stage. Hobby workspaces include 500 pipeline minutes/month — roughly 15–20 native builds — so watch the Billing page if deploys are frequent; beyond the included minutes Render bills $5 per 1,000 Starter minutes.
- **Runtime.** The binary is linked with `-H:+StaticExecutableWithDynamicLibC`, so the Debian 13 slim runtime only needs glibc and CA certificates (newer glibc than the Oracle Linux 10 builder). It runs as the non-root `fairbuy` user, listens on Render's injected `PORT`, and serves `/app/frontend/dist`, `/app/backoffice` and `/app/certs` from the working directory layout `StaticController` already probes. Expect startup in well under a second and a working set far below the JVM's, which is what makes the free 512 MB plan comfortable.
- **Hints.** Spring AOT generates the bean wiring; Jackson/Liquibase reflection and classpath resources are registered in `backend/src/main/java/com/fairbuy/config/NativeRuntimeHints.java`, and the reflective surface the metadata repository does not cover (Liquibase changelog parsing, SnakeYAML bean access) is captured from a tracing-agent run in `backend/src/main/resources/META-INF/native-image/com.fairbuy/fairbuy-backend/reflect-config.json` + `resource-config.json` (regeneration instructions in the `NativeRuntimeHints` javadoc). Library reachability metadata (pgjdbc, HikariCP, HttpClient) is merged by the native-maven-plugin from the GraalVM repository. When adding a Jackson-serialized type, register it in `NativeRuntimeHints` in the same change; primitive `boolean` DTO fields also need a setter (GraalVM native-image corrupts Boolean→Integer in its field-setter MethodHandle adaptation, oracle/graal#12596 — the CI native job smoke-tests this).
- **Verify before pushing.** Build the exact image Render builds and smoke-test it (demo mode needs no database or keys):

  ```bash
  podman build -f Dockerfile.native -t fairbuy:native .
  podman run --rm -p 4000:4000 -e PORT=4000 -e FAIRBUY_MODE=demo fairbuy:native
  curl localhost:4000/healthz && curl localhost:4000/api/bootstrap
  ```

  Also smoke-test against PostgreSQL (Liquibase migration on a fresh database) before deploying: the native binary must create the schema and answer `/health` with 200. Rollback is the one-line `dockerfilePath` change back to `./Dockerfile`; application code and database schema are identical between the two images, so no data migration is involved in switching either way.

## Optional third-party image fallback

`IMAGE_PROXY_FALLBACK` defaults to `wsrv`: an image download refused with HTTP
403 is retried once through the free wsrv.nl service. Public image URLs, including
query strings, are disclosed to that third party; no app cookies or credentials
are sent. To disable it, set `IMAGE_PROXY_FALLBACK=disabled` and restart/redeploy.
The service is best-effort and rate-limited, not guaranteed anti-bot access.
No API key is required. The browser continues using FairBuy's own `/api` routes;
no CSP relaxation or external browser embedding is needed.

## Supabase PostgreSQL

Use a dedicated `fairbuy_app` login, **not** the Supabase administrator password. Run [`scripts/setup-supabase.sql`](../scripts/setup-supabase.sql) once as the Supabase `postgres` administrator. Supply `FAIRBUY_DATABASE_PASSWORD` securely through the environment (a random value of at least 32 characters), together with the administrator connection settings `PGHOST`, `PGUSER` and `PGPASSWORD` from Supabase's Connect dialog:

```sh
PGSSLMODE=verify-full PGSSLROOTCERT=certs/supabase-ca.crt \
  psql -d postgres -f scripts/setup-supabase.sql
```

The script creates a private schema owned by `fairbuy_app` and sets that login's database-specific `search_path` to `fairbuy, pg_catalog`. The login cannot administer other databases or roles. Supabase's `anon` and `authenticated` browser roles have no access to the schema. Do not expose `fairbuy` through the Data API or grant those roles access; all application traffic goes through the Java backend and its existing owner checks. The script refuses to overwrite an existing role/schema; password rotation is a separate administrative action.

Use **Connect → Session pooler**, port **5432**, for the Render backend's IPv4 connections. Copy the pooler host from Supabase (do not derive the pooler cluster index from its region). Set Render's secret `DATABASE_URL` to this form, percent-encoding the generated role password:

```text
postgresql://fairbuy_app.<project-ref>:<percent-encoded-password>@<session-pooler-host>:5432/postgres?sslmode=verify-full&sslrootcert=certs/supabase-ca.crt
```

The checked-in [public Supabase root certificate](../certs/README.md) verifies the server certificate and hostname. Run the app from the repository root (`npm start`) so the certificate path resolves. Never disable certificate verification to work around a connection error. The PostgreSQL store creates immutable session identities and `session_versions`, legacy normalized tables, usage/admin tables and `discovery_jobs` inside the private schema on startup; no Supabase SDK, service-role API key or frontend credentials are required.

Before upgrading a populated deployment, take and verify a database backup. Startup migration converts any pre-normalization JSONB state, then migration `004_session_versions.sql` creates one immutable baseline per existing session at its current version. Earlier versions cannot be recovered. Existing normalized rows remain untouched after this baseline, and repeated migrations do not create duplicate baselines. Invalid legacy conversion aborts the migration rather than deleting a session. Allow migration to finish before sending traffic; inspect logs and verify existing searches. Stop/drain the old deployment's writers before migration: old application versions cannot write against the immutable schema. Rolling back application code alone is not supported; use a verified database backup and coordinated rollback.

`SUPABASE_PAT` is an operator-only management credential, not an app runtime variable. If it is set in the ignored `.env`, explicitly load that value for management operations rather than assuming a stale inherited shell variable has been overridden. Never print or commit the token.

### Replacing the initial Render deployment

Render cannot transfer an existing service between workspaces. The active deployment is in **My Workspace**, using its original `fairbuy.onrender.com` hostname and the existing service ID above. Do not move or recreate it as part of ordinary configuration changes. If a future workspace change is explicitly requested, retain all connection/provider/password secrets securely before deleting anything; a replacement service does not inherit them. Reconnecting Blueprint management must adopt this service, not replace it. The previous Render PostgreSQL database has already been removed and must not be reintroduced.

The owner explicitly approved discarding the initial Render database's data and downtime during this early-stage reset. This is not a general migration policy: take and verify backups before deleting any future populated deployment. Do not remove unrelated services from `My Workspace`.

Automatic deploys wait for GitHub checks to pass. This repository supplies CI with typechecking, build, PostgreSQL tests, Blueprint validation, dependency audit and mobile/desktop browser tests. On first deploy or if no checks run, use Render’s manual deploy controls as needed.

## Environment

Infrastructure and declared values are synchronized from `render.yaml` once the Blueprint is connected. `DISCOVERY_MODEL` and secrets are managed directly in Render with `sync: false`; `SELLER_SEARCH_MODEL` is declared as `muse-spark-1.3-contributor`. The application also falls back to that model if the variable is absent. For a genuinely new service, supply these values during onboarding; they are not inherited from another service.

| Variable | Default / purpose |
|---|---|
| `DATABASE_URL` | Secret Supabase Session pooler URL for `fairbuy_app.<project-ref>`, database `postgres`, with `sslmode=verify-full&sslrootcert=certs/supabase-ca.crt`; mandatory in live/production mode. |
| `MODEL_API_KEY` | Server-only secret; may be configured later without rebuilding frontend assets. |
| `ASK_MODEL` | `muse-spark-1.3-contributor`; question-asking and structured brief. |
| `CONFIGURE_MODEL` | `muse-spark-1.3-contributor`; Configure and Learn interpretation calls. |
| `DISCOVERY_MODEL` | `muse-spark-1.3-contributor`; discovery research and evidence extraction. |
| `SELLER_SEARCH_MODEL` | `muse-spark-1.3-contributor`; independent Buy-stage seller search and offer extraction. |
| `ASK_REASONING_EFFORT` | Render: `minimal` (app default `low`); Ask conversation and structured brief. |
| `CONFIGURE_REASONING_EFFORT` | `low`; Configure and Learn interpretation calls. |
| `DISCOVERY_REASONING_EFFORT` | Render: `medium` (app default `xhigh`); Meta discovery research. Mechanical evidence extraction stays at `low`, including with Brave search. |
| `SELLER_SEARCH_REASONING_EFFORT` | Render: `medium` (app default `xhigh`); one strong same-market seller search. Offer extraction stays at `low`. |
| `SEARCH_PROVIDER` | `meta` (default; Meta hosted web search, no extra search key) or `brave` (snippet-only; requires `BRAVE_API_KEY`). |
| `BRAVE_API_KEY` | Required secret only for `SEARCH_PROVIDER=brave`; the Meta key is still required for interpretation/extraction. |
| `BRAVE_MIN_INTERVAL_MS` | `1100`; serializes Brave calls in-process. Brave Free permits one request/second, so parallel broad/seller queries would otherwise return `429`. Set `0` only on a plan that allows higher concurrency. |
| `CATALOG_URL` | Published discovery catalog JSON. Defaults to `https://meta-hackers.github.io/fairbuy-sources-catalog/sources.json`. Must be HTTPS. |
| `CATALOG_SYNC_ON_START` | `false` (default) loads the persisted database catalog and waits for an admin sync; `true` also tries one background fetch after startup. A fresh database is empty until the first successful sync. |
| `INSTANT_CLASSIFIER_PROVIDER` | Render: `cloudflare` (app default `disabled`). Preview still requires both Cloudflare credentials and live mode. |
| `ILLUSTRATION_CLASSIFIER_PROVIDER` | Render: `cloudflare` (app default `disabled`). Optional existing-artwork classifier for unmatched product categories; requires live mode and Cloudflare credentials. Set `disabled` to opt out. |
| `ILLUSTRATION_CLASSIFIER_MODEL` | Defaults to `@cf/ibm-granite/granite-4.0-h-micro`. Operator-managed in Render Environment (`sync: false`); switch to a compatible Workers AI JSON-output chat model and save/redeploy. Independent of Instant classifier and main shopping models. |
| `INSTANT_CLASSIFIER_MODEL` | Render and server default, and the only accepted ID: `@cf/meta/llama-3.1-8b-instruct-fp8-fast`. The Meta Llama 3.1 8B FP8 and 3.2 1B/3B IDs were retired on 2026-11-20. Ordinary Instruct model, no separate thinking phase. See [model choices](INSTANT_CLASSIFIER.md#model-choices). |
| `CLOUDFLARE_ACCOUNT_ID` | Optional server-only account identifier, 32 hexadecimal characters. Not a Zone ID. |
| `CLOUDFLARE_API_TOKEN` | Optional server-only Workers AI Read + Edit token restricted to that account. Never use the Global API Key or expose in `VITE_*`. |
| `APP_ACCESS_TOKEN` | Fixed app password set privately in Render. Local empty value disables gate; not recommended for a public deployment. |
| `BACKOFFICE_ADMINS` | Secret JSON array of administrator usernames with `password` or `passwordHash`; preserve the existing Render value. See [backoffice setup](BACKOFFICE.md#administrator-accounts). |
| `APP_ORIGIN` | Optional exact HTTPS public origin for a custom domain, with no trailing slash. Default uses Render’s `RENDER_EXTERNAL_URL`. |
| `FAIRBUY_MODE` | `live`; use `demo` only for an explicitly labelled scripted preview. |
| `NODE_ENV` | `production` on Render: Secure cookies and database requirement. |
| `PORT` | Render-injected listen port (normally `10000`); fallback `4000` when unset/empty. The server binds to `0.0.0.0`, as required by [Render port binding](https://render.com/docs/web-services#port-binding). |
| `NODE_VERSION` | Render: `24.22.1`, matching `.node-version`. |

Reasoning effort settings accept `minimal`, `low`, `medium`, `high`, `xhigh` or `max`. `"max"` is available on `muse-wonder-1.0` and `muse-spark-1.3` but not on `muse-spark-1.3-contributor`. They replace the old shared `REASONING_EFFORT` variable, which is no longer used. Set the per-stage variables in your local `.env` or Render environment and restart/redeploy for changes to take effect.

Use model IDs your account actually supports. Defaults are configurable, not an assurance of account access. Provider errors are intentionally redacted; check model names, credits and provider dashboards. Never put secrets in `VITE_*`, frontend source, URLs or Git.

## Optional Cloudflare instant classifier

Create a Free Cloudflare account, then open Workers AI → Use REST API → Create a Workers AI API Token. Keep the restricted Read + Edit template and copy the account ID and token into the two server-only variables above. Set `INSTANT_CLASSIFIER_PROVIDER=cloudflare`. No domain, DNS change, Cloudflare Worker or paid plan is required. See [Cloudflare's REST setup](https://developers.cloudflare.com/workers-ai/get-started/rest-api/).

Render never reads a developer's local `.env` automatically. Set these four classifier variables directly on the existing `fairbuy` service without replacing unrelated environment variables. Deploy the integration code before expecting the new bootstrap flag or preview. Changing secrets alone does not deploy a local worktree. Leave `MODEL_API_KEY`, the main models, database and app password untouched.

Cloudflare currently grants 10,000 neurons/day, not 10,000 requests. On Workers Free, excess usage fails until the quota resets; upgrading to Paid allows charges beyond the allowance. Review [current pricing](https://developers.cloudflare.com/workers-ai/platform/pricing/). FairBuy treats all quota/provider/validation errors as a missing preview and keeps Send available. No automatic fallback spends Meta Model API credits. The application has process-local rate/call caps, not a provider-wide spending guarantee.

The preview disclosure appears before typing. Only the draft is sent, not the conversation or stored location. Cached previews are owner-isolated and expire after five minutes; provider retention policies still apply. Test with a synthetic draft and verify the classifier responds without changing session readiness. The automated suite uses HTTP mocks and never calls Cloudflare.

## Optional Cloudflare artwork classifier

For optional illustration classification, reuse the same Cloudflare credentials
and set `ILLUSTRATION_CLASSIFIER_PROVIDER=cloudflare` plus
`ILLUSTRATION_CLASSIFIER_MODEL=@cf/ibm-granite/granite-4.0-h-micro` in the existing
Render service’s Environment tab. No additional service or Worker is needed.
The model setting accepts compatible Workers AI IDs rather than a hardcoded
model allowlist; switching models does not require source changes. The adapter
does not configure thinking modes for arbitrary reasoning models. Only product
name/category are sent when local artwork matching fails, and failures retain
the generic image. See [artwork classification](ILLUSTRATIONS.md#optional-cloudflare-artwork-classifier)
for limits, privacy and model-switch behavior. No Render environment changes are
performed by editing this repository; apply these values when deploying.

## Optional Brave search

The default is `SEARCH_PROVIDER=meta`, which uses Meta hosted web search and returned priced seller offers in testing. Set `SEARCH_PROVIDER=brave` with `BRAVE_API_KEY` and redeploy/restart to use the optional Brave connector instead. Brave uses snippets, not full page extraction or CAPTCHA bypassing. Results may be sparse, and unrelated comparison articles are not seller offers. Brave calls are serialized with `BRAVE_MIN_INTERVAL_MS` (default `1100`) because the Free plan allows one request/second; discovery also rotates the curated seller plan across passes instead of querying only the first four domains. Crawlora is not implemented or required.

## Operations and recovery

- Keep **one web instance** until rate limits are backed by shared storage. PostgreSQL claims can coordinate workers across processes, but current abuse limiters are process-local.
- Jobs survive redeploys. A terminated job’s six-minute lease expires; it is reclaimed on a subsequent worker tick. After two interrupted attempts it fails visibly. A provider failure does not automatically burn another call; Refresh queues a new round subject to limits.
- Render gets up to 300 seconds for graceful shutdown; the app waits for active jobs/API calls, then closes PostgreSQL. Abrupt termination still uses lease recovery.
- Shopping-history retention: no automatic expiry or pruning. “New search” archives the current search without deleting versions, jobs or usage. Only confirmed backoffice maintenance purges a selected session. Operational diagnostics are separate: migration `006_diagnostics.sql` creates `diagnostic_events`; retention is managed externally, with no application TTL, scheduled cleanup or age-based filtering. Session-linked diagnostics still cascade on permanent purge. Complete state snapshots and diagnostics consume increasing storage; monitor database size and manage retention externally. Configure Supabase backups/recovery according to your own privacy/reliability policy.
- Review Supabase's plan limits, inactivity pausing and backup/recovery coverage before relying on this as a production service. Application retention is separate from provider retention and backups.
- Set Meta Model API/Brave project billing budgets/alerts. Rate limits, output tokens, search tool limits and the four-concurrent-job limit reduce usage but are **not a dollar-denominated spending guarantee**. Rotate `APP_ACCESS_TOKEN` and API keys if exposed.
- Custom domain: set `APP_ORIGIN=https://your-domain.example` exactly. Browser writes from other origins are rejected. API and frontend must stay on the same origin.
- Structured one-line JSON logs cover HTTP outcomes, session/queue/worker activity, provider calls, discovery passes and database migration, with elapsed milliseconds and result counts. Logs intentionally omit request bodies, chat text, prompts, secrets and upstream error bodies. Provider failures include HTTP status, model, provider error code/type/param and request id. Informational logs are suppressed in tests unless `FAIRBUY_LOG=1`. Do not add secret/prompt logging during troubleshooting.

## What is not deployed by the code

The Blueprint manages the Render web deployment and declares `SELLER_SEARCH_MODEL`, but not Supabase provisioning, secrets or the Discovery model value. Editing documentation or validating YAML does not reconnect the Blueprint. Verify the workspace, service ID, environment and health checks after configuration changes. No resources, external transactions or paid provider calls are created during the test suite. Account auth, seller inventory integrations, screenshots/audio, arbitrary crawling and payments are not implemented.
