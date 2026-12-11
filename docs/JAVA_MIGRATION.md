# Java migration evaluation

This document records the evaluation that motivated `feat/java-spring-boot-backend`
and the parity contract the Java implementation is held to. It is a migration
record, not user-facing product documentation (see [Architecture](Architecture.md)).

## Correction of the premise

The request referred to “the NestJS application”. The production backend in this
repository is **Express 5 + TypeScript** (`backend/package.json`), not NestJS.
Per [Architecture](Architecture.md): “The old NestJS/in-memory skeleton … [is] not
a parallel production engine. Express is intentionally the smaller same-origin
hosting layer.” There is no NestJS code to port; the parity target below is the
Express application and the shared `@fairbuy/core` contracts it consumes.

## Feasibility gates (verified 2026-12-11)

| Gate | Result |
|---|---|
| Java 25 available | OpenJDK 25.0.5.1 in the dev container; Maven 3.10.1. |
| Spring Boot 4.2.0 exists | Yes — `org.springframework.boot:spring-boot-starter-parent:4.2.0` on Maven Central (GA after 4.1.x and 4.2.0-RC2). |
| Boot 4.2 programming model | Spring Framework 7.1, Jackson 3.1.8 (`tools.jackson.*`, annotations stay `com.fasterxml.jackson.annotation.*`), Tomcat 11 embedded via `spring-boot-starter-webmvc`. |
| PostgreSQL compatibility | The current store already reads/writes complete JSONB snapshots in `session_versions.state`; SQL migrations 001–007 are idempotent DDL and are reused verbatim as Liquibase `sqlFile` changesets. A database created by the Express app is readable by the Java app and vice versa. |
| Migration engine | **Liquibase** (`db/changelog/db.changelog-master.yaml`, run programmatically in `PostgresStore.migrate()` with the existing startup-retry/readiness gate; Boot auto-config disabled). Changesets: 001, 002, 003, `003c` custom legacy-JSON conversion, 004–007, `007b` custom baseline revisions, `007c` drop legacy column. Verified on fresh DBs, pre-Liquibase TS/Java DBs (all changesets apply idempotently, no data loss), and a simulated pre-normalization DB (conversion → baseline revision → column dropped). |
| Frontend coupling | React/Vite frontend is backend-agnostic (same-origin `/api`, `/healthz`); only the static-serving host and dev proxy port change. `packages/core` TypeScript remains the frontend contract source; the Java side implements the same JSON wire shapes. |
| Render | Native Java runtimes lag JDK releases; a multi-stage Dockerfile (Temurin 25 + Node for the frontend build) makes the Java 25 / Boot 4.2.0 deployment reproducible independent of Render's runtime catalogue. See `render.yaml`/`Dockerfile`. |

## Options considered

1. **Side-by-side `backend-java/` module, delete TS after soak.** Safest rollback,
   but doubles CI surface and invites drift during the PR.
2. **Replace `backend/` in place (chosen).** One backend directory, one build
   (Maven), same SQL migrations moved to `src/main/resources/db/migration/`. The
   Express implementation remains reachable on `main` until merge; rollback is
   “do not merge” (or revert the merge commit). Render keeps serving the old
   service until the Blueprint syncs to a merged `main`.
3. **Rewrite with Spring Data JPA entities per normalized table.** Rejected: the
   live read path is already snapshot JSONB (`session_versions.state`); the
   normalized tables are migration input only. JPA would add a second, divergent
   persistence model for no behavioural gain. The Java port uses JDBC with the
   exact SQL of `store.ts` for identity, revisions, jobs, usage, diagnostics,
   admin sessions and the source catalog.

## Feature parity checklist (Express → requested)

- [x] Anonymous owner cookie (SHA-256 hashed), optional app-password gate,
      CSRF header + Origin checks, HttpOnly/SameSite cookies, 32 KiB body limit.
- [x] `/healthz` liveness (no DB) and `/health` readiness (post-migration).
- [x] Sessions: create/bootstrap/poll/archive, append-only versions, optimistic
      `SESSION_CONFLICT`, 15-active limit, no-op detection, identity-field guard.
- [x] Ask / Configure-chat / Learn via Meta Responses **streaming** API,
      schema-constrained JSON, `store:false`, per-stage models/efforts, no
      replay of paid calls on conflict.
- [x] Discovery worker: leased jobs (`FOR UPDATE SKIP LOCKED`, 6-min lease,
      max 2 interrupted attempts), ≤3 passes, 5-min hard deadline, progressive
      streaming extraction, activities, dropped-offer diagnostics.
- [x] Deterministic ranking 3.1.0 (price/soft/evidence), market + currency
      exclusions, `explainMissing`, Buy-stage seller search (separate job).
- [x] Evidence grounding: URL-in-sources, literal quotes, non-seller hosts,
      seller-page offer verification (price/stock), image resolution with
      validated public-HTTPS downloads, pinned public-IPv4 DNS, bounded
      redirects/size, wsrv.nl 403 fallback, byte cache.
- [x] Instant classifier + illustration classifier (Cloudflare Workers AI,
      grounding, caches, concurrency/daily caps, usage attribution).
- [x] Location reverse geocoding (Nominatim, rounded coords, 1 req/s, cache).
- [x] Source catalog in PostgreSQL, GitHub sync replacing all rows atomically.
- [x] Backoffice: scrypt admins, DB/mem admin sessions, strict cookies, login
      rate limit, sessions/history/usage/diagnostics/sources/purge APIs,
      static UI at `/backoffice/`.
- [x] Client diagnostics events, trace IDs, bounded async writer.
- [x] Usage accounting with price table and partial-cost semantics.
- [x] Rate limits (global API, access attempts, AI/hour+day, classifier,
      location, client events, admin login) — process-local, as before.
- [x] Same env-var surface (`MODEL_API_KEY`, `*_MODEL`, `*_REASONING_EFFORT`,
      `DATABASE_URL`, `APP_ACCESS_TOKEN`, `BACKOFFICE_ADMINS`, …).

## Known, deliberate differences

- **Process limits stay process-local** (single Render instance), exactly as in
  Express; no Redis was introduced.
- **Legacy pre-004 databases**: the Java migrator converts a legacy
  `shopping_sessions.data` JSONB column directly into a baseline revision.
  Databases with only normalized child rows and no `data` column and no
  `session_versions` are reconstructed from those child rows (same baseline
  semantics as `readLegacySession`). Run `npm run db:migrate` on `main` first
  if in doubt — both migrators are idempotent under the same advisory locks.
- **Jackson 3** (`tools.jackson`) replaces Jackson 2; JSON wire output is
  asserted by tests against the TypeScript shapes (field names, nullability).
- **Static assets** are served from the filesystem layout the Dockerfile
  produces (`frontend/dist`, `backoffice/`) with classpath fallbacks, instead of
  Express `express.static` relative to `backend/dist`.

## Verification

`backend/src/test/java` ports the behavioural core of the Vitest suites
(ranking, sources, missing, instant grounding, links, offer verification,
product images, JSON streaming, settings, providers’ normalization, demo
service flow, HTTP security/validation, admin auth, worker) plus a PostgreSQL
integration test gated on `TEST_DATABASE_URL` (same convention as CI on `main`).
Playwright e2e runs against the Java server in demo mode (`npm start`).
