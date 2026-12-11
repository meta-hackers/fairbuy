package com.fairbuy.web;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Scrypt;
import com.fairbuy.config.Settings;
import com.fairbuy.core.Sources;
import com.fairbuy.core.Validators;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.UsageStore;
import com.fairbuy.service.ShoppingService;
import com.fairbuy.service.SourceCatalogService;
import com.fairbuy.store.Store;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/admin")
public class AdminController {
  private static final String DUMMY_HASH = "scrypt:" + "0".repeat(32) + ":" + "0".repeat(128);
  private static final SecureRandom RANDOM = new SecureRandom();

  private final ShoppingService service;
  private final Settings config;
  private final SourceCatalogService catalog;
  private final AdminSessionStore adminSessions;
  private final RateLimiter limiter;

  public AdminController(ShoppingService service, Settings config, SourceCatalogService catalog,
                         AdminSessionStore adminSessions, RateLimiter limiter) {
    this.service = service;
    this.config = config;
    this.catalog = catalog;
    this.adminSessions = adminSessions;
    this.limiter = limiter;
  }

  private void requireConfigured() {
    if (config.BACKOFFICE_ADMINS.isEmpty()) {
      throw new AppError(503, "Backoffice access has not been configured.");
    }
  }

  private static String adminToken(HttpServletRequest req) {
    Map<String, String> cookies = SecurityFilter.parseCookies(req);
    String token = cookies.get("fairbuy_admin");
    return token != null && token.matches("^[a-f0-9]{64}$") ? token : null;
  }

  @ModelAttribute
  public void authenticate(HttpServletRequest req) {
    requireConfigured();
    if (req.getRequestURI().endsWith("/login")) return;
    String token = adminToken(req);
    if (token == null) throw new AppError(401, "Admin login required.");
    String key = AdminSessionStore.tokenHashOf(token);
    AdminSessionStore.Session session = adminSessions.find(key);
    Settings.Admin admin = config.BACKOFFICE_ADMINS.stream()
        .filter(a -> session != null && a.username().equals(session.username()))
        .findFirst().orElse(null);
    if (session == null || session.expiresAt().toEpochMilli() <= System.currentTimeMillis()
        || admin == null || !session.credentialHash().equals(Scrypt.sha256Hex(admin.passwordHash()))) {
      throw new AppError(401, "Admin login required.");
    }
    req.setAttribute("admin", admin.username());
    req.setAttribute("adminTokenHash", key);
  }

  @PostMapping("/login")
  public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    requireConfigured();
    limiter.check("admin-login:" + SecurityFilter.clientIp(req, config), 10, 900_000L,
        "Too many login attempts. Try again in 15 minutes.");
    var parsed = Validators.adminLogin(body);
    Settings.Admin admin = config.BACKOFFICE_ADMINS.stream()
        .filter(a -> a.username().equalsIgnoreCase(parsed.username()))
        .findFirst().orElse(null);
    boolean valid = Scrypt.verify(parsed.password(), admin != null ? admin.passwordHash() : DUMMY_HASH);
    if (admin == null || !valid) throw new AppError(401, "Incorrect username or password.");
    byte[] bytes = new byte[32];
    RANDOM.nextBytes(bytes);
    String token = HexFormat.of().formatHex(bytes);
    String oldToken = adminToken(req);
    adminSessions.create(AdminSessionStore.tokenHashOf(token), AdminSessionStore.tokenHashOf(oldToken),
        new AdminSessionStore.Session(admin.username(), Scrypt.sha256Hex(admin.passwordHash()),
            Instant.now().plusSeconds(8 * 3600)));
    return ResponseEntity.ok()
        .header("Set-Cookie", SecurityFilter.cookieHeader("fairbuy_admin", token, 8 * 3600,
            "/api/admin", "Strict", config.isProduction()))
        .body(Map.of("username", admin.username()));
  }

  @GetMapping("/me")
  public Map<String, Object> me(HttpServletRequest req) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("username", req.getAttribute("admin"));
    body.put("persistent", adminSessions.persistent());
    body.put("retentionDays", null);
    body.put("prices", config.AI_PRICE_TABLE);
    return body;
  }

  @GetMapping("/diagnostics")
  public Map<String, Object> diagnostics(@RequestParam Map<String, String> params) {
    String traceId = params.get("traceId");
    String sessionId = params.get("sessionId");
    String source = params.get("source");
    String level = params.get("level");
    int page = 1;
    if (traceId != null) { try { UUID.fromString(traceId); } catch (Exception e) { throw new Validators.InvalidInput("traceId"); } }
    if (sessionId != null) { try { UUID.fromString(sessionId); } catch (Exception e) { throw new Validators.InvalidInput("sessionId"); } }
    if (source != null && !Set.of("browser", "server").contains(source)) throw new Validators.InvalidInput("source");
    if (level != null && !Set.of("info", "warn", "error").contains(level)) throw new Validators.InvalidInput("level");
    if (params.get("page") != null) {
      try { page = Integer.parseInt(params.get("page")); }
      catch (Exception e) { throw new Validators.InvalidInput("page"); }
      if (page < 1 || page > 10000) throw new Validators.InvalidInput("page");
    }
    var result = service.diagnostics.list(new DiagnosticStore.Query(traceId, sessionId, source, level, page));
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("events", result.events());
    body.put("total", result.total());
    body.put("page", result.page());
    body.put("pageSize", result.pageSize());
    body.put("persistent", service.diagnostics.isPersistent());
    body.put("retentionDays", null);
    return body;
  }

  @PostMapping("/logout")
  public ResponseEntity<Void> logout(HttpServletRequest req) {
    adminSessions.delete((String) req.getAttribute("adminTokenHash"));
    String clear = SecurityFilter.cookieHeader("fairbuy_admin", "", 0, "/api/admin", "Strict", config.isProduction());
    return ResponseEntity.noContent().header("Set-Cookie", clear).build();
  }

  @GetMapping("/sessions")
  public Map<String, Object> sessions(@RequestParam(required = false, defaultValue = "") String search,
                                      @RequestParam(required = false, defaultValue = "") String stage,
                                      @RequestParam(required = false, defaultValue = "") String mode,
                                      @RequestParam(required = false) String page) {
    if (search.length() > 200) throw new Validators.InvalidInput("search");
    if (!Set.of("", "ask", "configure", "discovery", "buy").contains(stage)) throw new Validators.InvalidInput("stage");
    if (!Set.of("", "live", "demo").contains(mode)) throw new Validators.InvalidInput("mode");
    int pageNum = 1;
    if (page != null) {
      try { pageNum = Integer.parseInt(page); }
      catch (Exception e) { throw new Validators.InvalidInput("page"); }
      if (pageNum < 1 || pageNum > 100000) throw new Validators.InvalidInput("page");
    }
    Store.ListResult result = service.store.listSessions(search, stage, mode, pageNum);
    List<Map<String, Object>> sessions = new ArrayList<>();
    for (var s : result.sessions()) {
      Map<String, Object> entry = new LinkedHashMap<>();
      entry.put("id", s.id());
      entry.put("owner", s.owner());
      entry.put("stage", s.stage());
      entry.put("mode", s.mode());
      entry.put("category", s.category());
      entry.put("createdAt", s.createdAt());
      entry.put("updatedAt", s.updatedAt());
      entry.put("archived", s.archived());
      entry.put("usage", UsageStore.summarize(service.usage.get(s.id())));
      sessions.add(entry);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("sessions", sessions);
    body.put("total", result.total());
    body.put("page", pageNum);
    body.put("pageSize", 30);
    return body;
  }

  @GetMapping("/sessions/{sessionId}")
  public Map<String, Object> sessionDetail(@PathVariable String sessionId) {
    String id = uuidParam(sessionId);
    var session = service.store.get(id, null);
    var usage = service.usage.get(id);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("session", session);
    body.put("usage", usage);
    body.put("summary", UsageStore.summarize(usage));
    return body;
  }

  @GetMapping("/sessions/{sessionId}/history")
  public Map<String, Object> history(@PathVariable String sessionId) {
    String id = uuidParam(sessionId);
    return Map.of("revisions", service.store.history(id));
  }

  @PostMapping("/sessions/{sessionId}/purge")
  public ResponseEntity<Void> purge(@PathVariable String sessionId,
      @RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    String id = uuidParam(sessionId);
    String confirm = Validators.confirmSessionId(body);
    if (!confirm.equals(id)) {
      throw new AppError(400, "Confirm the exact session ID to permanently delete its history.", "CONFIRMATION_REQUIRED");
    }
    service.store.get(id, null);
    service.store.purge(id);
    service.usage.purgeMemory(id);
    service.diagnostics.purgeSession(id);
    Logger.warn("maintenance.session.purge.completed", Logger.fields("sessionId", id,
        "admin", req.getAttribute("admin")));
    return ResponseEntity.noContent().build();
  }

  private Map<String, Object> sourcePayload() {
    var entries = catalog.effective();
    Set<String> verticals = new LinkedHashSet<>(Sources.VERTICALS);
    for (var e : entries) verticals.addAll(e.verticals);
    List<String> sorted = new ArrayList<>(verticals);
    java.util.Collections.sort(sorted);
    Map<String, Object> body = new LinkedHashMap<>();
    var status = catalog.status();
    body.put("source", status.source());
    body.put("url", status.url());
    body.put("fetchedAt", status.fetchedAt());
    body.put("version", status.version());
    body.put("count", status.count());
    body.put("error", status.error());
    body.put("entries", entries);
    body.put("roles", Sources.ROLES);
    body.put("verticals", sorted);
    return body;
  }

  @GetMapping("/sources")
  public Map<String, Object> sources() { return sourcePayload(); }

  @PostMapping("/sources/sync")
  public Map<String, Object> syncSources() {
    catalog.sync();
    return sourcePayload();
  }

  private static String uuidParam(String value) {
    try { return UUID.fromString(value).toString(); }
    catch (Exception e) { throw new Validators.InvalidInput("sessionId"); }
  }
}
