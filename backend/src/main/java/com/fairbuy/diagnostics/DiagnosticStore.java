package com.fairbuy.diagnostics;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import com.fairbuy.config.Logger;
import com.fairbuy.core.JsonUtils;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Operational diagnostics — port of backend/src/diagnostics.ts.
 * Explicit allowlisted events only; bounded async writer; never on the request path.
 */
public class DiagnosticStore {
  public static final int PAGE_SIZE = 50;

  private static final Set<String> KINDS = Set.of(
      "image.request.started", "image.request.completed", "image.fetch.completed", "image.fetch.unavailable",
      "image.fetch.shared", "image.fallback.started", "image.page.completed", "image.page.unavailable",
      "image.page.no_candidates", "image.product.resolved", "image.recovery.shared",
      "client.image_unavailable", "client.runtime_error", "client.unhandled_rejection",
      "offer.verification.confirmed", "offer.verification.corrected", "offer.verification.unconfirmed");

  private static final Set<String> REASONS = Set.of(
      "http_status", "too_large", "content_type", "invalid_image", "network_or_timeout", "unsafe_redirect",
      "redirect_limit", "unavailable", "unexpected", "capacity", "not_on_page");
  private static final Set<String> ERROR_TYPES = Set.of(
      "Error", "TypeError", "ReferenceError", "SyntaxError", "RangeError", "UnknownError");
  private static final Set<String> DETAIL_KEYS = Set.of(
      "operation", "domain", "status", "durationMs", "reason", "available", "cached", "offers",
      "relatedTraceId", "errorType", "asset", "line", "column");

  private static final class ScopeState {
    DiagnosticEvent.Scope scope;
    DiagnosticStore store;
    List<DiagnosticEvent> events = new ArrayList<>();
  }

  private static final ThreadLocal<ScopeState> CURRENT = new ThreadLocal<>();

  private final JdbcTemplate jdbc; // null => memory
  private final List<DiagnosticEvent> memory = new ArrayList<>();
  private final BlockingQueue<DiagnosticEvent> queue = new LinkedBlockingQueue<>();
  private final AtomicBoolean running = new AtomicBoolean(false);
  private final Set<String> purged = new HashSet<>();
  private final List<String> purgedOrder = new ArrayList<>();

  public DiagnosticStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public boolean isPersistent() { return jdbc != null; }

  public static String currentTraceId() {
    ScopeState s = CURRENT.get();
    return s == null ? null : s.scope.traceId;
  }

  public static boolean validScope(DiagnosticEvent.Scope s) {
    if (s == null || s.traceId == null) return false;
    try { UUID.fromString(s.traceId); } catch (Exception e) { return false; }
    if (!Set.of("browser", "server").contains(s.source)) return false;
    if (s.sessionId != null) { try { UUID.fromString(s.sessionId); } catch (Exception e) { return false; } }
    if (s.roundId != null) { try { UUID.fromString(s.roundId); } catch (Exception e) { return false; } }
    if (s.productId != null && (s.productId.isBlank() || s.productId.length() > 100 || !s.productId.matches("^[\\w-]+$"))) return false;
    return true;
  }

  public static boolean validDetails(Map<String, Object> details) {
    if (details == null) return true;
    for (var e : details.entrySet()) {
      if (!DETAIL_KEYS.contains(e.getKey())) return false;
      Object v = e.getValue();
      switch (e.getKey()) {
        case "operation" -> { if (!Set.of("proxy", "recovery", "discovery").contains(String.valueOf(v))) return false; }
        case "domain" -> { if (v == null || !String.valueOf(v).matches("^[a-zA-Z0-9.-]+$") || String.valueOf(v).length() > 253) return false; }
        case "status" -> { if (!(v instanceof Number n) || n.intValue() < 0 || n.intValue() > 599) return false; }
        case "durationMs" -> { if (!(v instanceof Number n) || n.longValue() < 0 || n.longValue() > 3_600_000) return false; }
        case "reason" -> { if (!REASONS.contains(String.valueOf(v))) return false; }
        case "available", "cached" -> { if (!(v instanceof Boolean)) return false; }
        case "offers" -> { if (!(v instanceof Number n) || n.intValue() < 0 || n.intValue() > 10000) return false; }
        case "relatedTraceId" -> { try { UUID.fromString(String.valueOf(v)); } catch (Exception ex) { return false; } }
        case "errorType" -> { if (!ERROR_TYPES.contains(String.valueOf(v))) return false; }
        case "asset" -> { if (!String.valueOf(v).matches("^/assets/[\\w.-]+\\.js$") || String.valueOf(v).length() > 150) return false; }
        case "line", "column" -> { if (!(v instanceof Number n) || n.longValue() < 0 || n.longValue() > 10_000_000) return false; }
        default -> { }
      }
    }
    return true;
  }

  public static void record(String event, String level, Map<String, Object> details) {
    ScopeState scope = CURRENT.get();
    if (scope == null) return;
    if (!KINDS.contains(event) || !Set.of("info", "warn", "error").contains(level)) return;
    Map<String, Object> safeDetails = details == null ? Map.of() : details;
    if (!validDetails(safeDetails)) return;
    DiagnosticEvent e = new DiagnosticEvent();
    e.id = UUID.randomUUID().toString();
    e.traceId = scope.scope.traceId;
    e.source = scope.scope.source;
    e.sessionId = scope.scope.sessionId;
    e.roundId = scope.scope.roundId;
    e.productId = scope.scope.productId;
    e.event = event;
    e.level = level;
    e.details = new LinkedHashMap<>(safeDetails);
    e.createdAt = Instant.now().toString();
    synchronized (scope.events) {
      if (scope.events.size() >= 50) scope.events.remove(1);
      scope.events.add(e);
    }
    Map<String, Object> logFields = new LinkedHashMap<>();
    logFields.put("traceId", e.traceId);
    logFields.put("source", e.source);
    logFields.put("sessionId", e.sessionId);
    logFields.put("roundId", e.roundId);
    logFields.put("productId", e.productId);
    logFields.putAll(safeDetails);
    switch (level) {
      case "error" -> Logger.error(event, logFields);
      case "warn" -> Logger.warn(event, logFields);
      default -> Logger.info(event, logFields);
    }
  }

  /** Run action in a diagnostic scope; persist collected events afterwards (errors only, if requested). */
  public <T> T capture(DiagnosticEvent.Scope scopeInput, Supplier<T> action, boolean errorsOnly) {
    if (!validScope(scopeInput)) {
      Logger.warn("diagnostics.scope.invalid");
      return action.get();
    }
    ScopeState state = new ScopeState();
    state.scope = scopeInput;
    state.store = this;
    ScopeState previous = CURRENT.get();
    CURRENT.set(state);
    try {
      return action.get();
    } finally {
      if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
      List<DiagnosticEvent> events;
      synchronized (state.events) { events = new ArrayList<>(state.events); }
      if (!errorsOnly || events.stream().anyMatch(e -> !"info".equals(e.level))) enqueue(events);
    }
  }

  /** Snapshot of the current scope for propagation to worker threads (image enrichment). */
  public static DiagnosticEvent.Scope currentScopeSnapshot() {
    ScopeState s = CURRENT.get();
    return s == null ? null : s.scope;
  }

  public <T> T runWithScope(DiagnosticEvent.Scope scope, Supplier<T> action, boolean errorsOnly, DiagnosticStore store) {
    ScopeState state = new ScopeState();
    state.scope = scope;
    state.store = store;
    ScopeState previous = CURRENT.get();
    CURRENT.set(state);
    try {
      return action.get();
    } finally {
      if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
      List<DiagnosticEvent> events;
      synchronized (state.events) { events = new ArrayList<>(state.events); }
      if (!errorsOnly || events.stream().anyMatch(e -> !"info".equals(e.level))) store.enqueue(events);
    }
  }

  /** Discovery image enrichment: each product gets its own child trace. */
  public static String traceProductImage(String productId, Supplier<String> action, DiagnosticStore store) {
    DiagnosticEvent.Scope parent = currentScopeSnapshot();
    if (parent == null) return action.get();
    DiagnosticEvent.Scope child = new DiagnosticEvent.Scope(
        UUID.randomUUID().toString(), "server", parent.sessionId, parent.roundId, productId);
    long started = System.currentTimeMillis();
    return store.capture(child, () -> {
      try {
        String image = action.get();
        record("image.product.resolved", image != null ? "info" : "warn",
            Logger.fields("operation", "discovery", "available", image != null,
                "durationMs", (int) (System.currentTimeMillis() - started)));
        return image;
      } catch (RuntimeException e) {
        record("image.product.resolved", "error",
            Logger.fields("operation", "discovery", "available", false, "reason", "unexpected"));
        throw e;
      }
    }, true);
  }

  public void recordEvent(DiagnosticEvent input) {
    if (input == null || !validScope(new DiagnosticEvent.Scope(input.traceId, input.source, input.sessionId, input.roundId, input.productId))) return;
    if (!KINDS.contains(input.event) || !Set.of("info", "warn", "error").contains(input.level)) return;
    if (!validDetails(input.details)) return;
    input.id = UUID.randomUUID().toString();
    if (input.createdAt == null) input.createdAt = Instant.now().toString();
    enqueue(List.of(input));
  }

  private synchronized void enqueue(List<DiagnosticEvent> events) {
    List<DiagnosticEvent> accepted = new ArrayList<>();
    for (DiagnosticEvent e : events) {
      if (e.sessionId != null && purged.contains(e.sessionId)) continue;
      accepted.add(e);
    }
    int room = Math.max(0, 1000 - queue.size());
    int added = 0;
    for (DiagnosticEvent e : accepted) {
      if (added >= room) break;
      queue.offer(e);
      added++;
    }
    if (accepted.size() > room) Logger.warn("diagnostics.queue.full");
    if (!running.get() && !queue.isEmpty()) {
      running.set(true);
      Thread t = new Thread(this::drainLoop, "fairbuy-diagnostics");
      t.setDaemon(true);
      t.start();
    }
  }

  private void drainLoop() {
    try {
      while (true) {
        List<DiagnosticEvent> batch = new ArrayList<>();
        queue.drainTo(batch, 100);
        if (batch.isEmpty()) break;
        batch.removeIf(e -> e.sessionId != null && purged.contains(e.sessionId));
        if (batch.isEmpty()) continue;
        if (jdbc == null) {
          synchronized (memory) {
            Set<String> browserKeys = new HashSet<>();
            for (DiagnosticEvent e : memory) {
              if ("browser".equals(e.source)) browserKeys.add(e.traceId + ":" + e.event);
            }
            for (DiagnosticEvent e : batch) {
              String key = e.traceId + ":" + e.event;
              if ("browser".equals(e.source) && browserKeys.contains(key)) continue;
              if ("browser".equals(e.source)) browserKeys.add(key);
              memory.add(e);
            }
            while (memory.size() > 10000) memory.remove(0);
          }
        } else {
          try {
            persist(batch);
          } catch (Exception e) {
            Logger.error("diagnostics.persistence.failed", Logger.fields("events", batch.size()));
          }
        }
      }
    } finally {
      running.set(false);
      if (!queue.isEmpty()) enqueue(List.of());
    }
  }

  private void persist(List<DiagnosticEvent> events) {
    // Batched insert filtered to existing sessions, preserving order (port of the TS jsonb_to_recordset writer).
    StringBuilder sb = new StringBuilder();
    List<Object> params = new ArrayList<>();
    for (int i = 0; i < events.size(); i++) {
      DiagnosticEvent e = events.get(i);
      if (i > 0) sb.append(", ");
      sb.append("($").append(params.size() + 1).append(", $").append(params.size() + 2).append(", $").append(params.size() + 3)
          .append(", $").append(params.size() + 4).append(", $").append(params.size() + 5).append(", $").append(params.size() + 6)
          .append(", $").append(params.size() + 7).append(", $").append(params.size() + 8).append(", $").append(params.size() + 9)
          .append(", $").append(params.size() + 10).append(")");
      params.add(UUID.fromString(e.id));
      params.add(UUID.fromString(e.traceId));
      params.add(e.sessionId != null ? UUID.fromString(e.sessionId) : null);
      params.add(e.roundId != null ? UUID.fromString(e.roundId) : null);
      params.add(e.productId);
      params.add(e.source);
      params.add(e.level);
      params.add(e.event);
      params.add(JsonUtils.write(e.details == null ? Map.of() : e.details));
      params.add(java.sql.Timestamp.from(Instant.parse(e.createdAt)));
    }
    String sql = "INSERT INTO diagnostic_events (id, trace_id, session_id, round_id, product_id, source, level, event, details, created_at) "
        + "SELECT * FROM (VALUES " + sb + ") AS x(id, trace_id, session_id, round_id, product_id, source, level, event, details, created_at) "
        + "WHERE session_id IS NULL OR EXISTS (SELECT 1 FROM shopping_sessions s WHERE s.id = session_id) "
        + "ON CONFLICT DO NOTHING";
    jdbc.update(sql, params.toArray());
  }

  public void flush() {
    while (running.get()) {
      try { Thread.sleep(5); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
    }
    // One more drain pass in case enqueue raced the flag reset.
    if (!queue.isEmpty()) {
      running.set(true);
      drainLoop();
    }
  }

  public record Query(String traceId, String sessionId, String source, String level, int page) {}
  public record ListResult(List<DiagnosticEvent> events, int total, int page, int pageSize) {}

  public ListResult list(Query query) {
    int offset = (query.page() - 1) * PAGE_SIZE;
    if (jdbc == null) {
      flush();
      List<DiagnosticEvent> events;
      synchronized (memory) {
        events = memory.stream()
            .filter(e -> query.traceId() == null || query.traceId().equals(e.traceId))
            .filter(e -> query.sessionId() == null || query.sessionId().equals(e.sessionId))
            .filter(e -> query.source() == null || query.source().equals(e.source))
            .filter(e -> query.level() == null || query.level().equals(e.level))
            .sorted(Comparator.comparing(e -> e.createdAt))
            .toList();
      }
      List<DiagnosticEvent> ordered = new ArrayList<>(events);
      if (query.traceId() == null) java.util.Collections.reverse(ordered);
      int total = ordered.size();
      int from = Math.min(offset, total);
      int to = Math.min(offset + PAGE_SIZE, total);
      return new ListResult(ordered.subList(from, to), total, query.page(), PAGE_SIZE);
    }
    String where = "FROM diagnostic_events WHERE (?::uuid IS NULL OR trace_id = ?::uuid) "
        + "AND (?::uuid IS NULL OR session_id = ?::uuid) AND (?::text IS NULL OR source = ?) AND (?::text IS NULL OR level = ?)";
    Object[] values = {query.traceId(), query.traceId(), query.sessionId(), query.sessionId(),
        query.source(), query.source(), query.level(), query.level()};
    Integer total = jdbc.queryForObject("SELECT count(*) " + where, Integer.class, values);
    String order = query.traceId() != null ? "ASC" : "DESC";
    String sql = "SELECT id, trace_id AS \"traceId\", session_id AS \"sessionId\", round_id AS \"roundId\", "
        + "product_id AS \"productId\", source, level, event, details, created_at AS \"createdAt\" " + where
        + " ORDER BY created_at " + order + ", sequence " + order + " LIMIT 50 OFFSET ?";
    Object[] all = new Object[values.length + 1];
    System.arraycopy(values, 0, all, 0, values.length);
    all[values.length] = offset;
    List<DiagnosticEvent> rows = jdbc.query(sql, (rs, rowNum) -> {
      DiagnosticEvent e = new DiagnosticEvent();
      e.id = rs.getString("id");
      e.traceId = rs.getString("traceId");
      e.sessionId = rs.getString("sessionId");
      e.roundId = rs.getString("roundId");
      e.productId = rs.getString("productId");
      e.source = rs.getString("source");
      e.level = rs.getString("level");
      e.event = rs.getString("event");
      String detailsJson = rs.getString("details");
      e.details = detailsJson == null ? Map.of()
          : JsonUtils.MAPPER.readValue(detailsJson, new tools.jackson.core.type.TypeReference<Map<String, Object>>() {});
      e.createdAt = rs.getTimestamp("createdAt") != null ? rs.getTimestamp("createdAt").toInstant().toString() : null;
      return e;
    }, all);
    return new ListResult(rows, total == null ? 0 : total, query.page(), PAGE_SIZE);
  }

  public void purgeSession(String sessionId) {
    synchronized (purged) {
      purged.add(sessionId);
      purgedOrder.add(sessionId);
      while (purgedOrder.size() > 10000) {
        String oldest = purgedOrder.remove(0);
        purged.remove(oldest);
      }
    }
    queue.removeIf(e -> sessionId.equals(e.sessionId));
    synchronized (memory) {
      memory.removeIf(e -> sessionId.equals(e.sessionId));
    }
  }

  // Test/diagnostic introspection
  public List<DiagnosticEvent> memorySnapshot() {
    flush();
    synchronized (memory) { return new ArrayList<>(memory); }
  }
}
