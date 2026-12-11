# Backend (Java 25 / Spring Boot 4.2.0)

Spring Boot API with PostgreSQL persistence and a leased discovery worker. Live
interpretation and research use the Meta Model API Responses **REST API**
(streaming), not client-side keywords or demo fixtures.

- `src/main/java/com/fairbuy/core/`: shared contracts ported from `@fairbuy/core`
  (shopping config/session, deterministic ranking, source plans, missing-product
  explanations, instant-classifier grounding).
- `src/main/java/com/fairbuy/ai/`: Meta streaming client, Brave connector,
  demo provider, Cloudflare classifiers, prompts and structured-output schemas.
- `src/main/java/com/fairbuy/service/`: `ShoppingService` state transitions,
  leased-job worker, location resolver, DB-backed source catalog.
- `src/main/java/com/fairbuy/store/`: PostgreSQL store writing the same
  append-only `session_versions` JSONB snapshots as the former Express backend
  (databases are interchangeable; see [Java migration](../docs/JAVA_MIGRATION.md)),
  plus an in-memory store for demo/tests.
- `src/main/java/com/fairbuy/images/`: pinned-DNS public image/page fetching,
  seller-image extraction and offer verification.
- `src/main/java/com/fairbuy/web/`: security filter (owner/access cookies,
  CSRF, rate limits), REST + admin controllers, static frontend/backoffice host.
- `src/main/resources/db/changelog/db.changelog-master.yaml`: Liquibase
  changelog — SQL changesets execute `db/migration/001–007` verbatim
  (idempotent), with custom changesets for legacy JSONB conversion and
  baseline revisions. Runs at startup via `PostgresStore.migrate()`.

Run commands from the repository root. Requires JDK 25 and Maven 3.9+ (or the
included wrapper):

```bash
mvn -f backend/pom.xml spring-boot:run   # dev (uses .env / .env.backoffice if present)
mvn -f backend/pom.xml test              # JUnit suites (PostgreSQL gated on TEST_DATABASE_URL)
mvn -f backend/pom.xml package -DskipTests
java -jar backend/target/fairbuy-backend-1.0.0.jar
npm run db:migrate                       # apply migrations only, then exit
```

See [local setup](../README.md), [API](../docs/API.md),
[architecture](../docs/Architecture.md) and [deployment](../docs/DEPLOYMENT.md).
