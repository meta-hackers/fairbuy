package com.fairbuy.store;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import javax.sql.DataSource;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.Sources;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * PostgreSQL store — port of PostgresStore in store.ts. Session state lives in
 * immutable `session_versions.state` JSONB snapshots (identical wire/database
 * format to the Express app); SQL below mirrors the TS queries.
 */
public class PostgresStore implements Store {
  private final HikariDataSource dataSource;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate tx;
  private final PlatformTransactionManager txManager;

  public PostgresStore(String jdbcUrl) {
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(jdbcUrl);
    config.setMaximumPoolSize(3);
    config.setConnectionTimeout(5000);
    config.setIdleTimeout(10000);
    config.setConnectionInitSql("SET statement_timeout = 15000");
    this.dataSource = new HikariDataSource(config);
    this.jdbc = new JdbcTemplate(dataSource);
    this.txManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    this.tx = new TransactionTemplate(txManager);
  }

  public DataSource dataSource() { return dataSource; }
  @Override public JdbcTemplate jdbcTemplate() { return jdbc; }
  public TransactionTemplate transactions() { return tx; }

  /**
   * Runs the Liquibase changelog (db/changelog/db.changelog-master.yaml):
   * SQL changesets 001–007 in order, with custom changesets for legacy JSONB
   * conversion (after 003) and baseline revisions (after 007). Idempotent on
   * databases already migrated by Liquibase, this migrator's predecessor, or
   * the former TypeScript backend. Liquibase's own lock table serializes
   * concurrent deployments; AppConfig retries transient failures.
   */
  public void migrate() {
    long started = System.currentTimeMillis();
    java.sql.Connection conn = null;
    try {
      conn = dataSource.getConnection();
      liquibase.database.DatabaseConnection dbConnection =
          new liquibase.database.jvm.JdbcConnection(conn);
      var liquibase = new liquibase.Liquibase(
          "db/changelog/db.changelog-master.yaml",
          new liquibase.resource.ClassLoaderResourceAccessor(),
          dbConnection);
      liquibase.update(new liquibase.Contexts(), new liquibase.LabelExpression());
      Logger.info("database.migrated", Logger.fields("durationMs", System.currentTimeMillis() - started));
    } catch (Exception e) {
      throw new IllegalStateException("Database migration failed", e);
    } finally {
      if (conn != null) {
        try {
          if (!conn.isClosed()) conn.close();
        } catch (java.sql.SQLException ignored) {
          // Liquibase may already have closed its connection.
        }
      }
    }
  }

  Connection currentConnection() { return DataSourceUtils.getConnection(dataSource); }

  @Override
  public void create(String owner, ShoppingSession session, Object startup) {
    tx.execute(status -> {
      jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", (rs, n) -> null, owner);
      Integer count = jdbc.queryForObject(
          "SELECT count(*) FROM shopping_sessions s "
              + "CROSS JOIN LATERAL (SELECT archived FROM session_versions WHERE session_id = s.id ORDER BY version DESC LIMIT 1) v "
              + "WHERE owner_hash = ? AND NOT v.archived", Integer.class, owner);
      if (count != null && count >= 15) {
        throw new AppError(429, "Search limit reached. Close an older search before starting another.");
      }
      jdbc.update("INSERT INTO shopping_sessions (id, owner_hash, version, mode, stage, ask_session_id, configure_session_id, ready, selected_product_id, created_at, updated_at, startup_config) "
              + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz, ?::jsonb)",
          UUID.fromString(session.id), owner, session.version, session.mode, session.stage,
          UUID.fromString(session.askSessionId), UUID.fromString(session.configureSessionId),
          session.ready, session.selectedProductId, session.createdAt, session.updatedAt, JsonUtils.write(startup));
      insertRevision(SessionChanges.revision(null, session, "created"));
      Logger.info("database.session.created", Logger.fields("sessionId", session.id, "version", session.version));
      return null;
    });
  }

  @Override
  public ShoppingSession latest(String owner) {
    List<String> rows = jdbc.query(
        "SELECT v.state::text FROM shopping_sessions s "
            + "CROSS JOIN LATERAL (SELECT state, archived FROM session_versions WHERE session_id = s.id ORDER BY version DESC LIMIT 1) v "
            + "WHERE s.owner_hash = ? AND NOT v.archived ORDER BY s.created_at DESC, s.id DESC LIMIT 1",
        (rs, n) -> rs.getString(1), owner);
    return rows.isEmpty() ? null : JsonUtils.read(rows.get(0), ShoppingSession.class);
  }

  @Override
  public ShoppingSession get(String id, String owner) {
    List<Object[]> rows = jdbc.query(
        "SELECT v.state::text, v.archived FROM shopping_sessions s "
            + "CROSS JOIN LATERAL (SELECT state, archived FROM session_versions WHERE session_id = s.id ORDER BY version DESC LIMIT 1) v "
            + "WHERE s.id = ? AND (?::text IS NULL OR s.owner_hash = ?)",
        (rs, n) -> new Object[]{rs.getString(1), rs.getBoolean(2)},
        UUID.fromString(id), owner, owner);
    if (rows.isEmpty()) throw Store.notFound();
    if (owner != null && (Boolean) rows.get(0)[1]) throw Store.notFound();
    return JsonUtils.read((String) rows.get(0)[0], ShoppingSession.class);
  }

  @Override
  public ListResult listSessions(String search, String stage, String mode, int page) {
    String where = "FROM shopping_sessions s "
        + "CROSS JOIN LATERAL (SELECT state, archived FROM session_versions WHERE session_id = s.id ORDER BY version DESC LIMIT 1) v "
        + "WHERE (? = '' OR strpos(lower(s.id::text), lower(?)) > 0 OR strpos(lower(s.owner_hash), lower(?)) > 0 "
        + "OR strpos(lower(COALESCE(v.state->'config'->>'category', '')), lower(?)) > 0) "
        + "AND (? = '' OR v.state->>'stage' = ?) AND (? = '' OR s.mode = ?)";
    Object[] values = {search, search, search, search, stage, stage, mode, mode};
    Long total = jdbc.queryForObject("SELECT count(*) " + where, Long.class, values);
    List<SessionSummary> rows = jdbc.query(
        "SELECT s.id::text, s.owner_hash, v.state->>'stage', s.mode, v.archived, "
            + "v.state->'config'->>'category', s.created_at::text, v.state->>'updatedAt' " + where
            + " ORDER BY s.created_at DESC, s.id LIMIT 30 OFFSET ?",
        (rs, n) -> new SessionSummary(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
            rs.getString(6), rs.getString(7), rs.getString(8), rs.getBoolean(5)),
        search, search, search, search, stage, stage, mode, mode, (page - 1) * 30);
    return new ListResult(rows, total == null ? 0 : total);
  }

  @Override
  public List<SessionRevision> history(String id) {
    get(id, null);
    return jdbc.query(
        "SELECT version, parent_version, kind, archived, revoked_feedback_ids::text, created_at::text, state::text "
            + "FROM session_versions WHERE session_id = ? ORDER BY version",
        (rs, n) -> {
          String stateJson = rs.getString(7);
          ShoppingSession session = JsonUtils.read(stateJson, ShoppingSession.class);
          String revokedJson = rs.getString(5);
          List<String> revoked = revokedJson == null ? List.of()
              : JsonUtils.MAPPER.readValue(revokedJson, new tools.jackson.core.type.TypeReference<List<String>>() {});
          Object parent = rs.getObject(2);
          return new SessionRevision(rs.getInt(1), parent == null ? null : rs.getInt(2), rs.getString(3),
              rs.getBoolean(4), revoked, rs.getString(6), session);
        }, UUID.fromString(id));
  }

  private String sqlState(Throwable e) {
    Throwable cur = e;
    while (cur != null) {
      if (cur instanceof java.sql.SQLException se) return se.getSQLState();
      cur = cur.getCause();
    }
    return null;
  }

  @Override
  public ShoppingSession append(String id, String owner, Consumer<ShoppingSession> action, Integer expectedVersion) {
    long started = System.currentTimeMillis();
    for (int attempt = 0; attempt < 5; attempt++) {
      List<Object[]> rows = jdbc.query(
          "SELECT v.archived, v.state::text FROM shopping_sessions s "
              + "CROSS JOIN LATERAL (SELECT archived, state FROM session_versions WHERE session_id = s.id ORDER BY version DESC LIMIT 1) v "
              + "WHERE s.id = ? AND (?::text IS NULL OR s.owner_hash = ?)",
          (rs, n) -> new Object[]{rs.getBoolean(1), rs.getString(2)},
          UUID.fromString(id), owner, owner);
      if (rows.isEmpty() || (Boolean) rows.get(0)[0]) throw Store.notFound();
      ShoppingSession current = JsonUtils.read((String) rows.get(0)[1], ShoppingSession.class);
      if (expectedVersion != null && current.version != expectedVersion) throw Store.conflict();
      ShoppingSession next = SessionChanges.changed(current, action);
      if (next == null) return current;
      try {
        tx.execute(status -> {
          insertRevision(SessionChanges.revision(current, next, "changed"));
          enqueue(next);
          return null;
        });
      } catch (RuntimeException e) {
        String state = sqlState(e);
        if ("23503".equals(state)) throw Store.notFound();
        if (e instanceof DuplicateKeyException || "23505".equals(state)) {
          if (expectedVersion != null) throw Store.conflict();
          continue;
        }
        throw e;
      }
      Logger.info("database.session.appended", Logger.fields("sessionId", id, "version", next.version,
          "parentVersion", current.version, "durationMs", System.currentTimeMillis() - started));
      SessionChanges.logQueued(current, next);
      return next;
    }
    throw Store.conflict();
  }

  @Override
  public void archive(String id, String owner) {
    for (int attempt = 0; attempt < 5; attempt++) {
      List<Object[]> rows = jdbc.query(
          "SELECT v.state::text, v.archived FROM shopping_sessions s "
              + "CROSS JOIN LATERAL (SELECT state, archived FROM session_versions WHERE session_id = s.id ORDER BY version DESC LIMIT 1) v "
              + "WHERE s.id = ? AND s.owner_hash = ?",
          (rs, n) -> new Object[]{rs.getString(1), rs.getBoolean(2)},
          UUID.fromString(id), owner);
      if (rows.isEmpty() || (Boolean) rows.get(0)[1]) return;
      ShoppingSession current = JsonUtils.read((String) rows.get(0)[0], ShoppingSession.class);
      ShoppingSession next = JsonUtils.deepCopy(current);
      next.version++;
      next.updatedAt = java.time.Instant.now().toString();
      try {
        tx.execute(status -> {
          insertRevision(SessionChanges.revision(current, next, "archived"));
          return null;
        });
      } catch (RuntimeException e) {
        String state = sqlState(e);
        if ("23503".equals(state)) return;
        if (e instanceof DuplicateKeyException || "23505".equals(state)) continue;
        throw e;
      }
      Logger.info("session.archived", Logger.fields("sessionId", id, "version", next.version));
      return;
    }
    throw Store.conflict();
  }

  @Override
  public void purge(String id) {
    int n = jdbc.update("DELETE FROM shopping_sessions WHERE id = ?", UUID.fromString(id));
    if (n > 0) Logger.warn("maintenance.session.purged", Logger.fields("sessionId", id));
  }

  @Override
  public Job claim() {
    List<Job> rows = jdbc.query(
        "UPDATE discovery_jobs SET state = 'running', attempts = attempts + 1, lease_until = now() + interval '6 minutes' "
            + "WHERE id = (SELECT j.id FROM discovery_jobs j "
            + "CROSS JOIN LATERAL (SELECT archived FROM session_versions WHERE session_id = j.session_id ORDER BY version DESC LIMIT 1) v "
            + "WHERE NOT v.archived AND (j.state = 'queued' OR (j.state = 'running' AND j.lease_until < now())) "
            + "ORDER BY j.created_at FOR UPDATE OF j SKIP LOCKED LIMIT 1) "
            + "RETURNING id::text, session_id::text, attempts, kind",
        (rs, n) -> new Job(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4)));
    return rows.isEmpty() ? null : rows.get(0);
  }

  @Override
  public void finish(Job job) {
    jdbc.update("UPDATE discovery_jobs SET state = 'done', lease_until = NULL WHERE id = ? AND attempts = ?",
        UUID.fromString(job.id()), job.attempts());
  }

  @Override public void health() { jdbc.queryForObject("SELECT 1", Integer.class); }
  @Override public void close() { dataSource.close(); }

  @Override
  public PersistedSourceCatalog loadSourceCatalog() {
    DefaultTransactionDefinition def = new DefaultTransactionDefinition();
    def.setIsolationLevel(DefaultTransactionDefinition.ISOLATION_REPEATABLE_READ);
    TransactionTemplate repeatable = new TransactionTemplate(txManager, def);
    return repeatable.execute(status -> {
      List<Object[]> meta = jdbc.query("SELECT url, fetched_at::text, version FROM source_catalog_meta WHERE id = 1",
          (rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)});
      if (meta.isEmpty()) return null;
      List<com.fairbuy.core.SourceEntry> entries = jdbc.query(
          "SELECT domain, name, roles::text, verticals::text, countries::text, priority, note, enabled "
              + "FROM source_catalog_entries ORDER BY position, domain",
          (rs, n) -> {
            com.fairbuy.core.SourceEntry e = new com.fairbuy.core.SourceEntry();
            e.domain = rs.getString(1);
            e.name = rs.getString(2);
            e.roles = JsonUtils.MAPPER.readValue(rs.getString(3), new tools.jackson.core.type.TypeReference<List<String>>() {});
            e.verticals = JsonUtils.MAPPER.readValue(rs.getString(4), new tools.jackson.core.type.TypeReference<List<String>>() {});
            JsonNode countries = JsonUtils.MAPPER.readTree(rs.getString(5));
            if (countries.isString()) e.countries = countries.asString();
            else e.countries = JsonUtils.MAPPER.readValue(rs.getString(5), new tools.jackson.core.type.TypeReference<List<String>>() {});
            e.priority = rs.getInt(6);
            e.note = rs.getString(7);
            Object enabled = rs.getObject(8);
            e.enabled = enabled == null ? null : (Boolean) enabled;
            return e;
          });
      List<com.fairbuy.core.SourceEntry> validated = Sources.validateSourceCatalog(entries);
      return new PersistedSourceCatalog(validated, (String) meta.get(0)[0], (String) meta.get(0)[1], (String) meta.get(0)[2]);
    });
  }

  @Override
  public void replaceSourceCatalog(PersistedSourceCatalog catalog) {
    tx.execute(status -> {
      jdbc.query("SELECT pg_advisory_xact_lock(731692402)", (rs, n) -> null);
      jdbc.update("DELETE FROM source_catalog_entries");
      for (int i = 0; i < catalog.entries().size(); i++) {
        com.fairbuy.core.SourceEntry e = catalog.entries().get(i);
        jdbc.update("INSERT INTO source_catalog_entries (domain, name, roles, verticals, countries, priority, note, enabled, position) "
                + "VALUES (?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?, ?)",
            e.domain, e.name, JsonUtils.write(e.roles), JsonUtils.write(e.verticals), JsonUtils.write(e.countries),
            e.priority, e.note, e.enabled, i);
      }
      jdbc.update("INSERT INTO source_catalog_meta (id, url, fetched_at, version) VALUES (1, ?, ?::timestamptz, ?) "
              + "ON CONFLICT (id) DO UPDATE SET url = EXCLUDED.url, fetched_at = EXCLUDED.fetched_at, version = EXCLUDED.version",
          catalog.url(), catalog.fetchedAt(), catalog.version());
      Logger.info("database.source_catalog.replaced", Logger.fields("entries", catalog.entries().size(), "version", catalog.version()));
      return null;
    });
  }

  void insertRevision(SessionRevision entry) {
    insertRevision(jdbc, entry);
  }

  /** Static form so Liquibase custom changesets can insert through their managed connection. */
  static void insertRevision(JdbcTemplate jdbc, SessionRevision entry) {
    jdbc.update("INSERT INTO session_versions (session_id, version, parent_version, kind, archived, revoked_feedback_ids, state, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::timestamptz)",
        UUID.fromString(entry.session().id), entry.version(), entry.parentVersion(), entry.kind(), entry.archived(),
        JsonUtils.write(entry.revokedFeedbackIds()), JsonUtils.write(entry.session()), entry.createdAt());
  }

  private void enqueue(ShoppingSession session) {
    for (var round : session.rounds) {
      if ("queued".equals(round.status)) {
        jdbc.update("INSERT INTO discovery_jobs(id, session_id, kind) VALUES (?, ?, 'discovery') ON CONFLICT DO NOTHING",
            UUID.fromString(round.id), UUID.fromString(session.id));
      }
    }
    if (session.sellerSearch != null && "queued".equals(session.sellerSearch.status)) {
      jdbc.update("INSERT INTO discovery_jobs(id, session_id, kind) VALUES (?, ?, 'seller_search') ON CONFLICT DO NOTHING",
          UUID.fromString(session.sellerSearch.id), UUID.fromString(session.id));
    }
  }
}
