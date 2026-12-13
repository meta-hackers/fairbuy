package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.fairbuy.config.Settings;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.SourceEntry;
import com.fairbuy.service.SessionStartup;
import com.fairbuy.store.PostgresStore;
import com.fairbuy.store.Store;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** PostgreSQL integration — runs only when TEST_DATABASE_URL points at a dedicated test database (as in CI). */
class PostgresStoreTest {
  private static PostgresStore store;
  private static String jdbcUrl;
  private static final java.util.List<String> createdSessions = new java.util.ArrayList<>();

  @BeforeAll
  static void setup() {
    String url = System.getenv("TEST_DATABASE_URL");
    Assumptions.assumeTrue(url != null && !url.isBlank(), "TEST_DATABASE_URL not set");
    jdbcUrl = TestSettings.fromMap(Map.of("DATABASE_URL", url)).jdbcUrl();
    store = new PostgresStore(jdbcUrl);
    store.migrate();
    store.migrate(); // idempotent
  }

  @AfterAll
  static void cleanup() {
    if (store != null) {
      for (String id : createdSessions) {
        try { store.purge(id); } catch (RuntimeException ignored) { }
      }
      store.close();
    }
  }

  private ShoppingSession newSession() {
    String now = Instant.now().toString();
    ShoppingSession s = new ShoppingSession();
    s.id = UUID.randomUUID().toString();
    createdSessions.add(s.id);
    s.version = 0;
    s.mode = "demo";
    s.createdAt = now;
    s.updatedAt = now;
    s.stage = "ask";
    s.askSessionId = UUID.randomUUID().toString();
    s.configureSessionId = UUID.randomUUID().toString();
    s.config = ShoppingConfig.empty();
    return s;
  }

  @Test
  void liquibaseChangelogIsRecorded() {
    Integer changesets = store.jdbcTemplate().queryForObject(
        "SELECT count(*) FROM databasechangelog", Integer.class);
    assertNotNull(changesets);
    assertEquals(10, changesets.intValue());
    // Re-running migrate is a no-op and keeps the same executed set (idempotent SQL).
    store.migrate();
    Integer after = store.jdbcTemplate().queryForObject(
        "SELECT count(*) FROM databasechangelog WHERE id LIKE '00%'", Integer.class);
    assertEquals(10, after.intValue());
  }

  @Test
  void crudRevisionsAndOwnership() {
    var settings = TestSettings.fromMap(Map.of("FAIRBUY_MODE", "demo"));
    var session = newSession();
    String owner = "owner-" + UUID.randomUUID();
    store.create(owner, session, SessionStartup.build(settings, "demo"));

    assertEquals(session.id, store.get(session.id, owner).id);
    assertThrows(com.fairbuy.config.AppError.class, () -> store.get(session.id, "other-owner"));
    assertEquals(session.id, store.latest(owner).id);

    var appended = store.append(session.id, owner, s -> { s.stage = "configure"; }, 0);
    assertEquals(1, appended.version);
    // No-op append does not bump version.
    var noop = store.append(session.id, owner, s -> { s.stage = "configure"; }, null);
    assertEquals(1, noop.version);
    // Stale expected version conflicts.
    var error = assertThrows(com.fairbuy.config.AppError.class,
        () -> store.append(session.id, owner, s -> { s.stage = "buy"; }, 0));
    assertEquals(409, error.status);

    var history = store.history(session.id);
    assertEquals(2, history.size());
    assertEquals("created", history.get(0).kind());
    assertEquals("changed", history.get(1).kind());
    assertEquals(Integer.valueOf(0), history.get(1).parentVersion());

    // Startup config persisted atomically.
    String startup = store.jdbcTemplate().queryForObject(
        "SELECT startup_config::text FROM shopping_sessions WHERE id = ?", String.class, UUID.fromString(session.id));
    assertNotNull(startup);
    assertTrue(startup.contains("\"demo\""), startup);
    assertTrue(startup.contains("\"schemaVersion\": 1"), startup);

    store.archive(session.id, owner);
    assertThrows(com.fairbuy.config.AppError.class, () -> store.get(session.id, owner));
    assertNotNull(store.get(session.id, null));
    store.purge(session.id);
    assertThrows(com.fairbuy.config.AppError.class, () -> store.get(session.id, null));
  }

  @Test
  void jobsClaimLeaseAndFinish() {
    var settings = TestSettings.fromMap(Map.of("FAIRBUY_MODE", "demo"));
    var session = newSession();
    String owner = "owner-" + UUID.randomUUID();
    store.create(owner, session, SessionStartup.build(settings, "demo"));
    var round = new com.fairbuy.core.DiscoveryRound();
    round.id = UUID.randomUUID().toString();
    round.number = 1;
    round.attempt = 0;
    round.trigger = "configure";
    round.status = "queued";
    round.createdAt = Instant.now().toString();
    round.context = contextOf(session);
    store.append(session.id, owner, s -> s.rounds.add(round), null);

    var job = store.claim();
    assertNotNull(job);
    assertEquals(round.id, job.id());
    assertEquals(1, job.attempts());
    // Leased: another claim must not hand out the same job.
    var second = store.claim();
    assertTrue(second == null || !second.id().equals(job.id()));
    store.finish(job);
  }

  @Test
  void sourceCatalogReplacesAtomically() {
    SourceEntry e = new SourceEntry();
    e.domain = "shop.example.ch";
    e.name = "Example Shop";
    e.roles = List.of("seller");
    e.verticals = List.of("computers");
    e.countries = List.of("CH");
    e.priority = 3;
    store.replaceSourceCatalog(new Store.PersistedSourceCatalog(List.of(e),
        "https://example.org/sources.json", Instant.now().toString(), "v-test-1"));
    var loaded = store.loadSourceCatalog();
    assertNotNull(loaded);
    assertEquals(1, loaded.entries().size());
    assertEquals("shop.example.ch", loaded.entries().get(0).domain);
    assertEquals("v-test-1", loaded.version());
  }

  private static com.fairbuy.core.DiscoveryContext contextOf(ShoppingSession session) {
    var ctx = new com.fairbuy.core.DiscoveryContext();
    ctx.sessionId = session.id;
    ctx.discoverySessionId = UUID.randomUUID().toString();
    ctx.initialRequest = "";
    ctx.initialConfig = session.config;
    ctx.config = session.config;
    return ctx;
  }
}
