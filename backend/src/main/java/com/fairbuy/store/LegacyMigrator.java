package com.fairbuy.store;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.fairbuy.config.Logger;
import com.fairbuy.core.AttrValue;
import com.fairbuy.core.ChatMessage;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.DiscoveryRound;
import com.fairbuy.core.Evidence;
import com.fairbuy.core.Feedback;
import com.fairbuy.core.Field;
import com.fairbuy.core.FinalPrice;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.Requirement;
import com.fairbuy.core.Shopping;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.SourceInfo;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Database migration — port of PostgresStore.migrate() in store.ts.
 * Idempotent DDL serialized with a PostgreSQL advisory lock; legacy JSONB rows
 * (pre-normalization) are converted into baseline revisions, then normalized
 * child rows are read for sessions that predate session_versions.
 */
public class LegacyMigrator {
  private final PostgresStore store;
  private final JdbcTemplate jdbc;

  public LegacyMigrator(PostgresStore store) {
    this.store = store;
    this.jdbc = store.jdbcTemplate();
  }

  private static final String[] MIGRATIONS = {
      "001_initial.sql", "002_backoffice.sql", "003_session_startup.sql"
  };
  private static final String[] MIGRATIONS_AFTER_LEGACY = {
      "004_session_versions.sql", "005_source_catalog.sql", "006_diagnostics.sql", "007_seller_search.sql"
  };

  private void runScript(Connection conn, String name) {
    try (var in = getClass().getResourceAsStream("/db/migration/" + name);
         Statement st = conn.createStatement()) {
      if (in == null) throw new IllegalStateException("Missing migration " + name);
      String sql = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      // pgjdbc simple-query protocol executes the whole script, including DO $$ blocks.
      st.execute(sql);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("Migration failed: " + name, e);
    }
  }

  public void migrate() {
    long started = System.currentTimeMillis();
    TransactionTemplate tx = store.transactions();
    tx.execute(status -> {
      Connection conn = DataSourceUtils.getConnection(store.dataSource());
      try {
        try (Statement st = conn.createStatement()) {
          st.execute("SELECT pg_advisory_xact_lock(731692401)");
        }
        for (String name : MIGRATIONS) runScript(conn, name);
        boolean hasDataColumn = jdbc.queryForObject(
            "SELECT count(*) FROM information_schema.columns WHERE table_schema = current_schema() "
                + "AND table_name = 'shopping_sessions' AND column_name = 'data'", Integer.class) > 0;
        int migrated = 0;
        if (hasDataColumn) {
          List<Object[]> legacy = jdbc.query(
              "SELECT id::text, owner_hash, data::text FROM shopping_sessions WHERE data IS NOT NULL",
              (rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getString(3)});
          Logger.info("database.legacy_sessions.found", Logger.fields("sessions", legacy.size()));
          for (Object[] row : legacy) {
            try {
              JsonNode data = JsonUtils.MAPPER.readTree((String) row[2]);
              ShoppingSession session = normalizeLegacySession(data);
              writeLegacyIdentity(session, (String) row[1]);
              migrated++;
            } catch (RuntimeException e) {
              Logger.error("database.legacy_session.failed", Logger.fields("sessionId", row[0]));
              throw e;
            }
          }
          jdbc.update("ALTER TABLE shopping_sessions DROP COLUMN IF EXISTS data");
        }
        for (String name : MIGRATIONS_AFTER_LEGACY) runScript(conn, name);
        // Single baseline preserves state at upgrade time (port of the TS baseline loop).
        List<String> baselines = jdbc.query(
            "SELECT id::text FROM shopping_sessions s WHERE NOT EXISTS "
                + "(SELECT 1 FROM session_versions v WHERE v.session_id = s.id)",
            (rs, n) -> rs.getString(1));
        for (String id : baselines) {
          if (hasDataColumn) {
            // Freshly converted legacy JSON sessions: their in-memory form is the baseline.
            ShoppingSession session = legacyBaseline(id);
            if (session != null) store.insertRevision(SessionChanges.revision(null, session, "migrated"));
          } else {
            ShoppingSession session = readLegacySession(id);
            if (session != null) store.insertRevision(SessionChanges.revision(null, session, "migrated"));
          }
        }
        Logger.info("database.migrated", Logger.fields("durationMs", System.currentTimeMillis() - started,
            "legacySessionsMigrated", migrated, "droppedLegacyDataColumn", hasDataColumn));
        return null;
      } catch (RuntimeException e) {
        throw e;
      } catch (Exception e) {
        throw new IllegalStateException("Database migration failed", e);
      } finally {
        DataSourceUtils.releaseConnection(conn, store.dataSource());
      }
    });
  }

  private final Map<String, ShoppingSession> convertedLegacy = new HashMap<>();

  private ShoppingSession legacyBaseline(String id) {
    return convertedLegacy.get(id);
  }

  private void writeLegacyIdentity(ShoppingSession session, String owner) {
    jdbc.update("INSERT INTO shopping_sessions (id, owner_hash, version, mode, stage, ask_session_id, configure_session_id, ready, selected_product_id, created_at, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::timestamptz, ?::timestamptz) "
            + "ON CONFLICT (id) DO UPDATE SET version = EXCLUDED.version, mode = EXCLUDED.mode, stage = EXCLUDED.stage, "
            + "ask_session_id = EXCLUDED.ask_session_id, configure_session_id = EXCLUDED.configure_session_id, "
            + "ready = EXCLUDED.ready, selected_product_id = EXCLUDED.selected_product_id, "
            + "created_at = EXCLUDED.created_at, updated_at = EXCLUDED.updated_at",
        UUID.fromString(session.id), owner, session.version, session.mode, session.stage,
        parseUuidOrNull(session.askSessionId), parseUuidOrNull(session.configureSessionId),
        session.ready, session.selectedProductId, session.createdAt, session.updatedAt);
    convertedLegacy.put(session.id, session);
  }

  private static UUID parseUuidOrNull(String v) {
    if (v == null) return null;
    try { return UUID.fromString(v); } catch (Exception e) { return null; }
  }

  // ---- legacy JSONB normalization (port of normalizeLegacySession) ----

  static ShoppingSession normalizeLegacySession(JsonNode raw) {
    String now = Instant.now().toString();
    ShoppingConfig config = JsonUtils.MAPPER.readValue(raw.path("config").toString(), ShoppingConfig.class);
    if (raw.path("config").isMissingNode() || raw.path("config").isNull()) config = ShoppingConfig.empty();
    if (config.requirements == null) config.requirements = new ArrayList<>();
    List<DiscoveryRound> rounds = new ArrayList<>();
    JsonNode rawRounds = raw.path("rounds");
    if (rawRounds.isArray()) {
      for (JsonNode rNode : rawRounds) {
        rounds.add(normalizeLegacyRound(rNode, raw, config, now));
      }
    }
    ShoppingSession s = new ShoppingSession();
    s.id = text(raw, "id");
    s.version = intVal(raw, "version", 0);
    s.mode = textOr(raw, "mode", "demo");
    s.createdAt = textOr(raw, "createdAt", now);
    s.updatedAt = textOr(raw, "updatedAt", now);
    s.stage = textOr(raw, "stage", "ask");
    s.askSessionId = raw.path("askSessionId").isMissingNode() || raw.path("askSessionId").isNull()
        ? UUID.randomUUID().toString() : text(raw, "askSessionId");
    s.configureSessionId = raw.path("configureSessionId").isMissingNode() || raw.path("configureSessionId").isNull()
        ? UUID.randomUUID().toString() : text(raw, "configureSessionId");
    s.askMessages = readMessages(raw.path("askMessages"));
    s.configureMessages = readMessages(raw.path("configureMessages"));
    s.config = config;
    JsonNode ic = raw.path("initialConfig");
    s.initialConfig = ic.isMissingNode() || ic.isNull() ? null : JsonUtils.MAPPER.readValue(ic.toString(), ShoppingConfig.class);
    s.ready = raw.path("ready").asBoolean(false);
    s.missing = readStrings(raw.path("missing"));
    s.feedback = readFeedback(raw.path("feedback"));
    s.rounds = rounds;
    s.selectedProductId = raw.path("selectedProductId").isNull() ? null : text(raw, "selectedProductId");
    s.sellerSearch = null;
    return s;
  }

  private static DiscoveryRound normalizeLegacyRound(JsonNode r, JsonNode raw, ShoppingConfig config, String now) {
    DiscoveryRound round = new DiscoveryRound();
    round.id = text(r, "id");
    round.number = intVal(r, "number", 0);
    round.attempt = intVal(r, "attempt", 0);
    round.trigger = textOr(r, "trigger", "configure");
    round.status = textOr(r, "status", "queued");
    String createdAt = textOr(r, "createdAt", now);
    round.createdAt = createdAt;
    round.startedAt = r.path("startedAt").isMissingNode() ? createdAt
        : r.path("startedAt").isNull() ? null : text(r, "startedAt");
    JsonNode fin = r.path("finishedAt");
    round.finishedAt = fin.isMissingNode() || fin.isNull() ? null : fin.asString();
    if (r.path("durationMs").isNumber()) round.durationMs = r.path("durationMs").longValue();
    else if (round.finishedAt != null) {
      long from = Instant.parse(round.startedAt != null ? round.startedAt : createdAt).toEpochMilli();
      round.durationMs = Math.max(0, Instant.parse(round.finishedAt).toEpochMilli() - from);
    }
    round.products = new ArrayList<>();
    JsonNode products = r.path("products");
    if (products.isArray()) {
      for (JsonNode p : products) round.products.add(normalizeLegacyProduct(p, config));
    }
    round.sources = new ArrayList<>();
    JsonNode sources = r.path("sources");
    if (sources.isArray()) for (JsonNode src : sources) round.sources.add(new SourceInfo(text(src, "url"), text(src, "title")));
    round.summary = textOr(r, "summary", "");
    round.error = r.path("error").isNull() || r.path("error").isMissingNode() ? null : text(r, "error");
    DiscoveryContext ctx = new DiscoveryContext();
    ctx.sessionId = text(raw, "id");
    ctx.discoverySessionId = round.id;
    JsonNode rawCtx = r.path("context");
    ctx.initialRequest = rawCtx.isObject() ? textOr(rawCtx, "initialRequest", "") : "";
    ctx.initialConfig = rawCtx.isObject() && rawCtx.path("initialConfig").isObject()
        ? JsonUtils.MAPPER.readValue(rawCtx.path("initialConfig").toString(), ShoppingConfig.class) : config;
    ctx.config = rawCtx.isObject() && rawCtx.path("config").isObject()
        ? JsonUtils.MAPPER.readValue(rawCtx.path("config").toString(), ShoppingConfig.class) : config;
    ctx.previousProducts = new ArrayList<>();
    ctx.discardedProducts = new ArrayList<>();
    ctx.feedback = new ArrayList<>();
    if (rawCtx.isObject() && rawCtx.path("previousProducts").isArray()) {
      // Legacy context products carry the old price shape; reuse product normalization.
      for (JsonNode p : rawCtx.path("previousProducts")) ctx.previousProducts.add(normalizeLegacyProduct(p, config));
    }
    if (rawCtx.isObject() && rawCtx.path("discardedProducts").isArray()) {
      for (JsonNode p : rawCtx.path("discardedProducts")) ctx.discardedProducts.add(normalizeLegacyProduct(p, config));
    }
    if (rawCtx.isObject()) ctx.feedback = readFeedback(rawCtx.path("feedback"));
    round.context = ctx;
    round.ranking = null;
    return round;
  }

  private static Product normalizeLegacyProduct(JsonNode p, ShoppingConfig config) {
    Product product = new Product();
    product.id = text(p, "id");
    product.name = textOr(p, "name", "");
    product.summary = textOr(p, "summary", "");
    product.why = textOr(p, "why", "");
    product.tradeoffs = readStrings(p.path("tradeoffs"));
    product.imageUrl = p.path("imageUrl").isString() ? p.path("imageUrl").asString() : null;
    product.offers = new ArrayList<>();
    JsonNode offers = p.path("offers");
    if (offers.isArray()) {
      for (JsonNode o : offers) {
        Offer offer = JsonUtils.MAPPER.readValue(o.toString(), Offer.class);
        // Legacy price: keep only the item component as final listed price.
        JsonNode price = o.path("price");
        String currency = price.path("currency").isTextual() ? price.path("currency").asString() : config.currency;
        Long amount = null;
        if (price.path("amountCents").isNumber()) amount = price.path("amountCents").longValue();
        else {
          JsonNode comps = price.path("components");
          if (comps.isArray()) {
            for (JsonNode c : comps) {
              if ("item".equals(c.path("kind").asString(null)) && c.path("amountCents").isNumber()
                  && !"unknown".equals(c.path("status").asString(null))) {
                amount = c.path("amountCents").longValue();
              }
            }
          }
        }
        offer.price = new FinalPrice(currency, amount);
        product.offers.add(offer);
      }
    }
    return product;
  }

  // ---- normalized child rows reader (port of readLegacySession) ----

  private static final String CHILDREN_SQL = """
      SELECT
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.scope) FROM session_configs x WHERE x.session_id = ?), '[]'::jsonb) AS configs,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.scope, x.position) FROM session_config_requirements x WHERE x.session_id = ?), '[]'::jsonb) AS config_requirements,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.position) FROM session_missing x WHERE x.session_id = ?), '[]'::jsonb) AS missing,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.phase, x.position) FROM session_messages x WHERE x.session_id = ?), '[]'::jsonb) AS messages,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.position) FROM session_feedback x WHERE x.session_id = ?), '[]'::jsonb) AS feedback,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.feedback_id, x.position) FROM feedback_requirements x JOIN session_feedback f ON f.id = x.feedback_id WHERE f.session_id = ?), '[]'::jsonb) AS feedback_requirements,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.number) FROM discovery_rounds x WHERE x.session_id = ?), '[]'::jsonb) AS rounds,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.scope) FROM round_configs x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS round_configs,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.scope, x.position) FROM round_config_requirements x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS round_config_requirements,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.position) FROM round_feedback x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS round_feedback,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.feedback_id, x.position) FROM round_feedback_requirements x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS round_feedback_requirements,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.position) FROM round_products x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS products,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.product_id, x.position) FROM round_product_tradeoffs x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS tradeoffs,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.product_id, x.position) FROM round_offers x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS offers,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.product_id, x.offer_id, x.scope, x.position) FROM round_offer_evidence x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS evidence,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.product_id, x.offer_id, x.position) FROM round_offer_attributes x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS attributes,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.product_id, x.offer_id, x.attribute_key, x.position) FROM round_offer_attribute_evidence x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS attribute_evidence,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.product_id, x.offer_id, x.position) FROM round_offer_missing x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS offer_missing,
        COALESCE((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.round_id, x.position) FROM round_sources x JOIN discovery_rounds r ON r.id = x.round_id WHERE r.session_id = ?), '[]'::jsonb) AS sources
      """;

  private ShoppingSession readLegacySession(String id) {
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT id::text AS id, version, mode, stage, ask_session_id::text AS ask_session_id, "
        + "configure_session_id::text AS configure_session_id, ready, selected_product_id, created_at::text AS created_at, updated_at::text AS updated_at "
        + "FROM shopping_sessions WHERE id = ?", UUID.fromString(id));
    if (rows.isEmpty()) return null;
    Map<String, Object> row = rows.get(0);
    JsonNode data = jdbc.query(CHILDREN_SQL, (rs, n) -> {
      Map<String, String> cols = new LinkedHashMap<>();
      var md = rs.getMetaData();
      Map<String, JsonNode> outMap = new LinkedHashMap<>();
      JsonNode obj = JsonUtils.MAPPER.createObjectNode();
      for (int i = 1; i <= md.getColumnCount(); i++) {
        String col = md.getColumnLabel(i);
        String val = rs.getString(i);
        ((tools.jackson.databind.node.ObjectNode) obj).set(col, JsonUtils.MAPPER.readTree(val == null ? "[]" : val));
      }
      return obj;
    }, id, id, id, id, id, id, id, id, id, id, id, id, id, id, id, id, id, id, id).stream().findFirst().orElse(null);
    if (data == null) return null;

    ShoppingSession s = new ShoppingSession();
    s.id = str(row.get("id"));
    s.version = row.get("version") == null ? 0 : ((Number) row.get("version")).intValue();
    s.mode = str(row.get("mode"));
    s.stage = str(row.get("stage"));
    s.askSessionId = str(row.get("ask_session_id"));
    s.configureSessionId = str(row.get("configure_session_id"));
    s.ready = Boolean.TRUE.equals(row.get("ready"));
    s.selectedProductId = str(row.get("selected_product_id"));
    s.createdAt = isoText(str(row.get("created_at")));
    s.updatedAt = isoText(str(row.get("updated_at")));

    Map<String, JsonNode> configs = new HashMap<>();
    for (JsonNode c : data.path("configs")) configs.put(text(c, "scope"), c);
    Map<String, List<JsonNode>> configReqs = group(data.path("config_requirements"), n -> text(n, "scope"));
    s.config = buildConfig(configs.get("current"), configReqs.getOrDefault("current", List.of()));
    s.initialConfig = configs.containsKey("initial")
        ? buildConfig(configs.get("initial"), configReqs.getOrDefault("initial", List.of())) : null;

    s.askMessages = new ArrayList<>();
    s.configureMessages = new ArrayList<>();
    for (JsonNode m : data.path("messages")) {
      ChatMessage cm = new ChatMessage(text(m, "role"), text(m, "content"));
      if ("ask".equals(text(m, "phase"))) s.askMessages.add(cm); else s.configureMessages.add(cm);
    }
    Map<String, List<JsonNode>> learnedByFeedback = group(data.path("feedback_requirements"), n -> text(n, "feedback_id"));
    s.feedback = new ArrayList<>();
    for (JsonNode f : data.path("feedback")) {
      s.feedback.add(buildFeedback(f, learnedByFeedback.getOrDefault(text(f, "id"), List.of())));
    }
    s.missing = new ArrayList<>();
    for (JsonNode m : data.path("missing")) s.missing.add(text(m, "label"));

    Map<String, JsonNode> roundConfigs = new HashMap<>();
    for (JsonNode c : data.path("round_configs")) roundConfigs.put(text(c, "round_id") + "|" + text(c, "scope"), c);
    Map<String, List<JsonNode>> roundConfigReqs = group(data.path("round_config_requirements"),
        n -> text(n, "round_id") + "|" + text(n, "scope"));
    Map<String, List<JsonNode>> roundFeedback = group(data.path("round_feedback"), n -> text(n, "round_id"));
    Map<String, List<JsonNode>> tradeoffs = group(data.path("tradeoffs"), n -> text(n, "round_id") + "|" + text(n, "product_id"));
    Map<String, List<JsonNode>> offerRows = group(data.path("offers"), n -> text(n, "round_id") + "|" + text(n, "product_id"));
    Map<String, List<JsonNode>> evidence = group(data.path("evidence"),
        n -> text(n, "round_id") + "|" + text(n, "product_id") + "|" + text(n, "offer_id") + "|" + text(n, "scope"));
    Map<String, List<JsonNode>> attributes = group(data.path("attributes"),
        n -> text(n, "round_id") + "|" + text(n, "product_id") + "|" + text(n, "offer_id"));
    Map<String, List<JsonNode>> attrEvidence = group(data.path("attribute_evidence"),
        n -> text(n, "round_id") + "|" + text(n, "product_id") + "|" + text(n, "offer_id") + "|" + text(n, "attribute_key"));
    Map<String, List<JsonNode>> offerMissing = group(data.path("offer_missing"),
        n -> text(n, "round_id") + "|" + text(n, "product_id") + "|" + text(n, "offer_id"));
    Map<String, List<JsonNode>> sources = group(data.path("sources"), n -> text(n, "round_id"));
    Map<String, List<JsonNode>> productsByRound = group(data.path("products"), n -> text(n, "round_id"));

    s.rounds = new ArrayList<>();
    List<Product> previousProducts = new ArrayList<>();
    java.util.Set<String> seenProducts = new java.util.HashSet<>();
    for (JsonNode r : data.path("rounds")) {
      DiscoveryRound round = new DiscoveryRound();
      round.id = text(r, "id");
      round.number = intVal(r, "number", 0);
      round.attempt = intVal(r, "attempt", 0);
      round.trigger = text(r, "trigger_kind");
      round.status = text(r, "status");
      round.createdAt = isoText(text(r, "created_at"));
      round.startedAt = isoText(text(r, "started_at"));
      round.finishedAt = isoText(text(r, "finished_at"));
      round.durationMs = r.path("duration_ms").isNumber() ? r.path("duration_ms").longValue() : null;
      round.summary = textOr(r, "summary", "");
      round.error = r.path("error").isNull() ? null : text(r, "error");
      round.products = new ArrayList<>();
      for (JsonNode p : productsByRound.getOrDefault(round.id, List.of())) {
        Product prod = new Product();
        prod.id = text(p, "product_id");
        prod.name = text(p, "name");
        prod.summary = text(p, "summary");
        prod.why = text(p, "why");
        prod.imageUrl = p.path("image_url").isNull() ? null : text(p, "image_url");
        prod.tradeoffs = new ArrayList<>();
        for (JsonNode t : tradeoffs.getOrDefault(round.id + "|" + prod.id, List.of())) prod.tradeoffs.add(text(t, "text"));
        prod.offers = new ArrayList<>();
        for (JsonNode o : offerRows.getOrDefault(round.id + "|" + prod.id, List.of())) {
          prod.offers.add(buildOffer(o, evidence, attributes, attrEvidence, offerMissing));
        }
        round.products.add(prod);
      }
      DiscoveryContext ctx = new DiscoveryContext();
      ctx.sessionId = s.id;
      ctx.discoverySessionId = round.id;
      ctx.initialRequest = textOr(r, "initial_request", "");
      ctx.initialConfig = buildConfig(roundConfigs.get(round.id + "|initial"),
          roundConfigReqs.getOrDefault(round.id + "|initial", List.of()));
      ctx.config = buildConfig(roundConfigs.get(round.id + "|current"),
          roundConfigReqs.getOrDefault(round.id + "|current", List.of()));
      List<Feedback> ctxFeedback = new ArrayList<>();
      for (JsonNode f : roundFeedback.getOrDefault(round.id, List.of())) ctxFeedback.add(buildFeedbackFromRound(f, data));
      ctx.feedback = ctxFeedback;
      ctx.previousProducts = new ArrayList<>(previousProducts);
      java.util.Set<String> discardedIds = new java.util.HashSet<>();
      for (JsonNode f : roundFeedback.getOrDefault(round.id, List.of())) {
        if (!f.path("product_id").isNull()) discardedIds.add(text(f, "product_id"));
      }
      ctx.discardedProducts = previousProducts.stream().filter(p -> discardedIds.contains(p.id)).toList();
      round.context = ctx;
      round.sources = new ArrayList<>();
      for (JsonNode src : sources.getOrDefault(round.id, List.of())) {
        round.sources.add(new SourceInfo(text(src, "url"), text(src, "title")));
      }
      round.ranking = (!round.products.isEmpty() || !"queued".equals(round.status))
          ? Shopping.rankProducts(round.products, ctx) : null;
      s.rounds.add(round);
      for (Product p : round.products) {
        if (seenProducts.add(p.id)) previousProducts.add(p);
      }
    }
    return s;
  }

  private Feedback buildFeedbackFromRound(JsonNode f, JsonNode data) {
    Feedback fb = new Feedback();
    fb.id = text(f, "feedback_id");
    fb.productId = f.path("product_id").isNull() ? null : text(f, "product_id");
    fb.productName = f.path("product_name").isNull() ? null : text(f, "product_name");
    fb.reason = text(f, "reason");
    fb.at = isoText(text(f, "created_at"));
    fb.learned = new ArrayList<>();
    for (JsonNode r : data.path("round_feedback_requirements")) {
      if (text(r, "round_id").equals(text(f, "round_id")) && text(r, "feedback_id").equals(fb.id)) {
        fb.learned.add(buildRequirement(r));
      }
    }
    return fb;
  }

  private Offer buildOffer(JsonNode o, Map<String, List<JsonNode>> evidenceMap,
                           Map<String, List<JsonNode>> attributesMap,
                           Map<String, List<JsonNode>> attrEvidenceMap,
                           Map<String, List<JsonNode>> missingMap) {
    String roundId = text(o, "round_id"), productId = text(o, "product_id"), offerId = text(o, "offer_id");
    String offerKey = roundId + "|" + productId + "|" + offerId;
    List<Evidence> offerEvidence = toEvidence(evidenceMap.getOrDefault(offerKey + "|offer", List.of()));
    List<Evidence> conditionEvidence = toEvidence(evidenceMap.getOrDefault(offerKey + "|condition", List.of()));
    Offer offer = new Offer();
    offer.schemaVersion = 1;
    offer.id = offerId;
    offer.category = text(o, "category");
    offer.mode = text(o, "mode");
    offer.provenanceUrl = text(o, "provenance_url");
    offer.fetchedAt = isoText(text(o, "fetched_at"));
    offer.availability = text(o, "availability");
    offer.title = text(o, "title");
    offer.seller = text(o, "seller");
    String condStatus = text(o, "condition_status");
    String condValue = o.path("condition_value").isNull() ? null : text(o, "condition_value");
    if ("unknown".equals(condStatus)) offer.condition = Field.unknown();
    else if ("estimate".equals(condStatus)) {
      offer.condition = new Field.Estimate<>(condValue, o.path("condition_note").isNull() ? "" : text(o, "condition_note"));
    } else {
      List<Evidence> ev = !conditionEvidence.isEmpty() ? conditionEvidence : offerEvidence;
      if ("verified".equals(condStatus)) offer.condition = new Field.Verified<>(condValue, ev);
      else offer.condition = new Field.SellerClaim<>(condValue, ev);
    }
    offer.price = new FinalPrice(text(o, "currency"),
        o.path("final_price_cents").isNumber() ? o.path("final_price_cents").longValue() : null);
    offer.attributes = new LinkedHashMap<>();
    for (JsonNode a : attributesMap.getOrDefault(offerKey, List.of())) {
      String key = text(a, "attribute_key");
      String status = text(a, "status");
      if ("unknown".equals(status)) { offer.attributes.put(key, Field.unknown()); continue; }
      AttrValue value = buildAttrValue(a);
      if (value == null) continue;
      List<Evidence> ev = toEvidence(attrEvidenceMap.getOrDefault(offerKey + "|" + key, List.of()));
      if ("estimate".equals(status)) {
        offer.attributes.put(key, new Field.Estimate<>(value, a.path("note").isNull() ? "" : text(a, "note")));
      } else if ("verified".equals(status)) {
        offer.attributes.put(key, new Field.Verified<>(value, ev));
      } else {
        offer.attributes.put(key, new Field.SellerClaim<>(value, ev));
      }
    }
    offer.missing = new ArrayList<>();
    for (JsonNode m : missingMap.getOrDefault(offerKey, List.of())) offer.missing.add(text(m, "label"));
    offer.evidence = offerEvidence;
    return offer;
  }

  private static AttrValue buildAttrValue(JsonNode a) {
    String kind = a.path("kind").isNull() ? null : text(a, "kind");
    if (kind == null) return null;
    return switch (kind) {
      case "number" -> a.path("number_value").isNumber()
          ? new AttrValue.NumberVal(a.path("number_value").doubleValue(), a.path("unit").isNull() ? "" : text(a, "unit")) : null;
      case "bool" -> a.path("boolean_value").isBoolean() ? new AttrValue.BoolVal(a.path("boolean_value").booleanValue()) : null;
      case "enum" -> a.path("text_value").isTextual() ? new AttrValue.EnumVal(text(a, "text_value")) : null;
      case "text" -> a.path("text_value").isTextual() ? new AttrValue.TextVal(text(a, "text_value")) : null;
      default -> null;
    };
  }

  private static List<Evidence> toEvidence(List<JsonNode> rows) {
    List<Evidence> out = new ArrayList<>();
    for (JsonNode e : rows) {
      out.add(new Evidence(text(e, "source_type"), text(e, "ref"),
          e.path("snippet").isNull() ? null : text(e, "snippet"), isoText(text(e, "captured_at"))));
    }
    return out;
  }

  private static ShoppingConfig buildConfig(JsonNode row, List<JsonNode> requirements) {
    ShoppingConfig c = new ShoppingConfig();
    if (row == null) {
      c.currency = "EUR";
      return c;
    }
    c.category = row.path("category").isNull() ? null : text(row, "category");
    c.purpose = row.path("purpose").isNull() ? null : text(row, "purpose");
    c.budgetMin = null; // normalized schema has no budget_min column (TS baseline behaves the same)
    c.budgetMax = row.path("budget_max").isNumber() ? row.path("budget_max").doubleValue() : null;
    c.budgetHard = row.path("budget_hard").asBoolean(false);
    c.currency = row.path("currency").isTextual() ? text(row, "currency") : "EUR";
    c.country = row.path("country").isNull() ? null : text(row, "country");
    c.city = row.path("city").isNull() ? null : text(row, "city");
    c.requirements = new ArrayList<>();
    for (JsonNode r : requirements) c.requirements.add(buildRequirement(r));
    return c;
  }

  private static Requirement buildRequirement(JsonNode r) {
    Requirement req = new Requirement();
    req.label = text(r, "label");
    req.hard = r.path("hard").asBoolean(false);
    req.attribute = r.path("attribute").isNull() ? null : text(r, "attribute");
    req.op = r.path("op").isNull() ? null : text(r, "op");
    req.value = r.path("value").isMissingNode() ? null : JsonUtils.MAPPER.readValue(r.path("value").toString(), Object.class);
    req.unit = r.path("unit").isNull() ? null : text(r, "unit");
    return req;
  }

  private static Feedback buildFeedback(JsonNode f, List<JsonNode> learnedRows) {
    Feedback fb = new Feedback();
    fb.id = text(f, "id");
    fb.productId = f.path("product_id").isNull() ? null : text(f, "product_id");
    fb.productName = f.path("product_name").isNull() ? null : text(f, "product_name");
    fb.reason = text(f, "reason");
    fb.at = isoText(text(f, "created_at"));
    fb.learned = new ArrayList<>();
    for (JsonNode r : learnedRows) fb.learned.add(buildRequirement(r));
    return fb;
  }

  private static List<ChatMessage> readMessages(JsonNode node) {
    List<ChatMessage> out = new ArrayList<>();
    if (node.isArray()) for (JsonNode m : node) out.add(new ChatMessage(text(m, "role"), text(m, "content")));
    return out;
  }

  private static List<String> readStrings(JsonNode node) {
    List<String> out = new ArrayList<>();
    if (node.isArray()) for (JsonNode m : node) out.add(m.isTextual() ? m.asString() : m.toString());
    return out;
  }

  private static List<Feedback> readFeedback(JsonNode node) {
    List<Feedback> out = new ArrayList<>();
    if (node.isArray()) {
      for (JsonNode f : node) {
        Feedback fb = new Feedback();
        fb.id = text(f, "id");
        fb.productId = f.path("productId").isNull() ? null : text(f, "productId");
        fb.productName = f.path("productName").isNull() ? null : text(f, "productName");
        fb.reason = text(f, "reason");
        fb.at = text(f, "at");
        fb.learned = new ArrayList<>();
        JsonNode learned = f.path("learned");
        if (learned.isArray()) for (JsonNode r : learned) {
          fb.learned.add(JsonUtils.MAPPER.readValue(r.toString(), Requirement.class));
        }
        out.add(fb);
      }
    }
    return out;
  }

  private static Map<String, List<JsonNode>> group(JsonNode array, java.util.function.Function<JsonNode, String> by) {
    Map<String, List<JsonNode>> out = new LinkedHashMap<>();
    if (array != null && array.isArray()) {
      for (JsonNode row : array) out.computeIfAbsent(by.apply(row), k -> new ArrayList<>()).add(row);
    }
    return out;
  }

  // ---- node helpers ----

  static String text(JsonNode node, String field) {
    JsonNode v = node.get(field);
    return v == null || v.isNull() ? null : v.asString();
  }

  static String textOr(JsonNode node, String field, String def) {
    String v = text(node, field);
    return v == null ? def : v;
  }

  static int intVal(JsonNode node, String field, int def) {
    JsonNode v = node.get(field);
    return v != null && v.isNumber() ? v.intValue() : def;
  }

  static String str(Object v) { return v == null ? null : String.valueOf(v); }

  /** Postgres timestamptz text -> ISO instant text (best effort). */
  static String isoText(String v) {
    if (v == null) return null;
    try {
      return Instant.parse(v).toString();
    } catch (Exception e) {
      return v;
    }
  }
}
