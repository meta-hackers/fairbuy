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

## Configuration

`src/main/resources/application.yml` maps deployment variables to validated
Spring Boot properties (`fairbuy.mode`, `fairbuy.database-url`, etc.).
Use `--fairbuy.mode=demo` for a command-line override. Spring's `server.port`
defaults to `PORT` or 4000. Local `.env` and `.env.backoffice` files are
optional Java properties files: use `KEY=value` without `export` or shell
quotes. The admin generator's single-quoted JSON is supported.

## GraalVM native executable

Production (Render) runs a GraalVM native image, not the fat jar. The
`native` Maven profile comes from `spring-boot-starter-parent` 4.2.0 (it pins
`native-maven-plugin` 1.1.18 and wires the `process-aot` /
`add-reachability-metadata` executions); `pom.xml` only declares the plugin
and the build arguments. Spring AOT hints for Jackson databind, the Liquibase
custom changesets and classpath resources live in
`src/main/java/com/fairbuy/config/NativeRuntimeHints.java` — register new
serialized types there.

```bash
# Requires GraalVM JDK 25 (native-image) as JAVA_HOME; no GraalVM needed for
# the JVM commands above. The container route (below) needs no local GraalVM.
mvn -f backend/pom.xml -Pnative native:compile -DskipTests
backend/target/fairbuy-backend        # native executable (demo: FAIRBUY_MODE=demo)

# Full production image (same build Render runs from Dockerfile.native):
podman build -f Dockerfile.native -t fairbuy:native .
podman run --rm -p 4000:4000 -e PORT=4000 -e FAIRBUY_MODE=demo fairbuy:native
```

`mvn package` still builds the JVM jar (see `../Dockerfile`, kept as the
rollback image). See [deployment](../docs/DEPLOYMENT.md) for the Render setup.

See [local setup](../README.md), [API](../docs/API.md),
[architecture](../docs/Architecture.md) and [deployment](../docs/DEPLOYMENT.md).
