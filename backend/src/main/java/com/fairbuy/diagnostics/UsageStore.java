package com.fairbuy.diagnostics;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Settings;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** AI token usage accounting — port of backend/src/usage.ts. */
public class UsageStore {
  public static final class Scope {
    String sessionId;
    String roundId;
    String phase;
    List<UsageEvent> events = new ArrayList<>();
  }

  private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

  private final JdbcTemplate jdbc; // null => memory
  private final List<UsageEvent> memory = new ArrayList<>();

  public UsageStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public boolean isPersistent() { return jdbc != null; }

  public <T> T capture(String sessionId, String phase, String roundId, Supplier<T> action) {
    Scope scope = new Scope();
    scope.sessionId = sessionId;
    scope.phase = phase;
    scope.roundId = roundId;
    Scope previous = CURRENT.get();
    CURRENT.set(scope);
    try {
      return action.get();
    } finally {
      if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
      for (UsageEvent e : scope.events) {
        try { save(e); }
        catch (Exception ex) { Logger.error("usage.persistence.failed", Logger.fields("sessionId", sessionId, "eventId", e.id)); }
      }
    }
  }

  /** Snapshot for propagation into enrichment worker threads. */
  public Scope snapshot() {
    Scope s = CURRENT.get();
    if (s == null) return null;
    Scope copy = new Scope();
    copy.sessionId = s.sessionId; copy.roundId = s.roundId; copy.phase = s.phase;
    copy.events = s.events; // shared sink list: provider calls append into the parent capture
    return copy;
  }

  public <T> T runWith(Scope snapshot, Supplier<T> action) {
    if (snapshot == null) return action.get();
    Scope previous = CURRENT.get();
    CURRENT.set(snapshot);
    try { return action.get(); }
    finally {
      if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
    }
  }

  private void save(UsageEvent e) {
    if (jdbc == null) {
      synchronized (memory) { memory.add(e); }
      return;
    }
    // Parent locking serializes with deletion; deleted sessions never regain usage rows.
    jdbc.update("INSERT INTO ai_usage (id, session_id, round_id, phase, operation, provider, model, status, "
        + "input_tokens, output_tokens, cached_tokens, reasoning_tokens, duration_ms, estimated_cost_usd, created_at) "
        + "SELECT $1, id, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15 FROM shopping_sessions WHERE id = $2 FOR KEY SHARE",
        UUID.fromString(e.id), UUID.fromString(e.sessionId), e.roundId, e.phase, e.operation, e.provider,
        e.model, e.status,
        e.inputTokens == null ? null : e.inputTokens.intValue(),
        e.outputTokens == null ? null : e.outputTokens.intValue(),
        e.cachedTokens == null ? null : e.cachedTokens.intValue(),
        e.reasoningTokens == null ? null : e.reasoningTokens.intValue(),
        (int) e.durationMs,
        e.estimatedCostUsd,
        java.sql.Timestamp.from(Instant.parse(e.createdAt)));
  }

  public List<UsageEvent> get(String sessionId) {
    if (jdbc == null) {
      synchronized (memory) {
        return memory.stream().filter(e -> e.sessionId.equals(sessionId)).toList();
      }
    }
    return jdbc.query("SELECT id, session_id AS \"sessionId\", round_id AS \"roundId\", phase, operation, provider, model, status, "
        + "input_tokens AS \"inputTokens\", output_tokens AS \"outputTokens\", cached_tokens AS \"cachedTokens\", "
        + "reasoning_tokens AS \"reasoningTokens\", duration_ms AS \"durationMs\", estimated_cost_usd AS \"estimatedCostUsd\", "
        + "created_at AS \"createdAt\" FROM ai_usage WHERE session_id = ? ORDER BY created_at, id",
        (rs, n) -> {
          UsageEvent e = new UsageEvent();
          e.id = rs.getString("id");
          e.sessionId = rs.getString("sessionId");
          e.roundId = rs.getString("roundId");
          e.phase = rs.getString("phase");
          e.operation = rs.getString("operation");
          e.provider = rs.getString("provider");
          e.model = rs.getString("model");
          e.status = rs.getString("status");
          e.inputTokens = rs.getObject("inputTokens") == null ? null : rs.getLong("inputTokens");
          e.outputTokens = rs.getObject("outputTokens") == null ? null : rs.getLong("outputTokens");
          e.cachedTokens = rs.getObject("cachedTokens") == null ? null : rs.getLong("cachedTokens");
          e.reasoningTokens = rs.getObject("reasoningTokens") == null ? null : rs.getLong("reasoningTokens");
          e.durationMs = rs.getLong("durationMs");
          double cost = rs.getDouble("estimatedCostUsd");
          e.estimatedCostUsd = rs.wasNull() ? null : cost;
          e.createdAt = rs.getTimestamp("createdAt") != null ? rs.getTimestamp("createdAt").toInstant().toString() : null;
          return e;
        }, sessionId);
  }

  // PostgreSQL usage is removed by the session FK cascade during admin maintenance.
  public void purgeMemory(String sessionId) {
    synchronized (memory) { memory.removeIf(e -> e.sessionId.equals(sessionId)); }
  }

  // ---- recording (static, mirrors recordUsage) ----

  private static Long count(JsonNode usage, String... paths) {
    if (usage == null) return null;
    for (String path : paths) {
      JsonNode cur = usage;
      for (String part : path.split("\\.")) {
        if (cur == null) break;
        cur = cur.get(part);
      }
      if (cur != null && cur.isNumber() && cur.isIntegralNumber()) {
        long v = cur.longValue();
        if (v >= 0) return v;
      }
      if (cur != null && cur.isNumber()) return null;
    }
    return null;
  }

  public static void recordUsage(String provider, String model, String operation, String status,
                                 long durationMs, JsonNode rawUsage, Map<String, Settings.Rates> prices) {
    Scope scope = CURRENT.get();
    if (scope == null) return;
    Long inputTokens = count(rawUsage, "input_tokens", "prompt_tokens");
    Long outputTokens = count(rawUsage, "output_tokens", "completion_tokens");
    Long cached = count(rawUsage, "input_tokens_details.cached_tokens", "prompt_tokens_details.cached_tokens");
    Long reasoning = count(rawUsage, "output_tokens_details.reasoning_tokens", "completion_tokens_details.reasoning_tokens");
    Settings.Rates rates = prices == null ? null : prices.getOrDefault(model, prices.get("*"));
    UsageEvent e = new UsageEvent();
    e.id = UUID.randomUUID().toString();
    e.sessionId = scope.sessionId;
    e.roundId = scope.roundId;
    e.phase = scope.phase;
    e.provider = provider;
    e.model = model;
    e.operation = operation;
    e.status = status;
    e.durationMs = durationMs;
    e.inputTokens = inputTokens;
    e.outputTokens = outputTokens;
    e.cachedTokens = cached;
    e.reasoningTokens = reasoning;
    e.estimatedCostUsd = (rates != null && inputTokens != null && outputTokens != null)
        ? (inputTokens * rates.input() + outputTokens * rates.output()) / 1_000_000 : null;
    e.createdAt = Instant.now().toString();
    synchronized (scope.events) { scope.events.add(e); }
  }

  public static void recordUsage(String provider, String model, String operation, String status, long durationMs) {
    recordUsage(provider, model, operation, status, durationMs, null, null);
  }

  /** Admin summary: sums known values; partial when any value is missing. */
  public static Map<String, Object> summarize(List<UsageEvent> events) {
    Map<String, Object> out = new java.util.LinkedHashMap<>();
    out.put("calls", events.size());
    out.put("inputTokens", sumOrNull(events, e -> e.inputTokens));
    out.put("outputTokens", sumOrNull(events, e -> e.outputTokens));
    out.put("estimatedCostUsd", sumCostOrNull(events));
    boolean partial = events.stream().anyMatch(e -> e.inputTokens == null || e.outputTokens == null || e.estimatedCostUsd == null);
    out.put("partial", partial);
    return out;
  }

  private static Object sumOrNull(List<UsageEvent> events, java.util.function.Function<UsageEvent, Long> get) {
    List<Long> known = events.stream().map(get).filter(v -> v != null).toList();
    if (known.isEmpty()) return null;
    return known.stream().mapToLong(Long::longValue).sum();
  }

  private static Object sumCostOrNull(List<UsageEvent> events) {
    List<Double> known = events.stream().map(e -> e.estimatedCostUsd).filter(v -> v != null).toList();
    if (known.isEmpty()) return null;
    return known.stream().mapToDouble(Double::doubleValue).sum();
  }

  public List<UsageEvent> memorySnapshot(String sessionId) { return get(sessionId); }
}
