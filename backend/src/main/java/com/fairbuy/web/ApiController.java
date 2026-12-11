package com.fairbuy.web;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import jakarta.servlet.http.HttpServletRequest;
import com.fairbuy.ai.InstantClassifier;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Settings;
import com.fairbuy.core.Validators;
import com.fairbuy.core.Shopping;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingLocation;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.diagnostics.DiagnosticEvent;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.images.ImageProxyService;
import com.fairbuy.images.ImageProxyService.PublicImage;
import com.fairbuy.images.Links;
import com.fairbuy.images.ProductImageResolver;
import com.fairbuy.service.LocationResolver;
import com.fairbuy.service.ShoppingService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
public class ApiController {
  private final ShoppingService service;
  private final Settings config;
  private final LocationResolver locations;
  private final InstantClassifier classifier;
  private final ReadyState ready;
  private final RateLimiter limiter;
  private final ImageProxyService imageProxy;
  private final ProductImageResolver productImages;

  public ApiController(ShoppingService service, Settings config, LocationResolver locations,
                       InstantClassifier classifier, ReadyState ready, RateLimiter limiter,
                       ImageProxyService imageProxy, ProductImageResolver productImages) {
    this.service = service;
    this.config = config;
    this.locations = locations;
    this.classifier = classifier;
    this.ready = ready;
    this.limiter = limiter;
    this.imageProxy = imageProxy;
    this.productImages = productImages;
  }

  private static String owner(HttpServletRequest req) { return (String) req.getAttribute("ownerHash"); }
  private static boolean access(HttpServletRequest req) { return Boolean.TRUE.equals(req.getAttribute("access")); }
  private static String ip(HttpServletRequest req, Settings config) { return SecurityFilter.clientIp(req, config); }

  private void aiLimits(HttpServletRequest req) {
    limiter.check("ai-owner:" + owner(req), 45, 3_600_000L, "AI request limit reached. Try again in an hour.");
  }

  private void dailyAiLimits(HttpServletRequest req) {
    limiter.check("ai-ip:" + ip(req, config), 150, 86_400_000L, "Daily AI limit reached for this network.");
    aiLimits(req);
  }

  private static String requireSessionId(String id) {
    try { UUID.fromString(id); }
    catch (Exception e) { throw new AppError(400, "Invalid search ID."); }
    return id;
  }

  private static ShoppingSession current(ShoppingSession session) {
    return Shopping.withCurrentRankings(session);
  }

  // ---- health ----

  @GetMapping({"/healthz"})
  public ResponseEntity<Map<String, String>> healthz() {
    return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(Map.of("status", "ok"));
  }

  @GetMapping({"/health"})
  public ResponseEntity<Map<String, String>> health() {
    if (!ready.isReady()) {
      return ResponseEntity.status(503).header(HttpHeaders.CACHE_CONTROL, "no-store")
          .body(Map.of("status", "unavailable"));
    }
    try {
      service.store.health();
      return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
          .body(Map.of("status", "ok"));
    } catch (RuntimeException e) {
      return ResponseEntity.status(503).header(HttpHeaders.CACHE_CONTROL, "no-store")
          .body(Map.of("status", "unavailable"));
    }
  }

  // ---- bootstrap / access / location ----

  @GetMapping("/api/bootstrap")
  public Map<String, Object> bootstrap(HttpServletRequest req) {
    ShoppingSession latest = access(req) ? service.store.latest(owner(req)) : null;
    ShoppingSession session = latest != null && config.FAIRBUY_MODE.equals(latest.mode) ? current(latest) : null;
    var body = new java.util.LinkedHashMap<String, Object>();
    body.put("mode", config.FAIRBUY_MODE);
    body.put("accessRequired", !access(req));
    body.put("aiConfigured", "demo".equals(config.FAIRBUY_MODE) || (config.MODEL_API_KEY != null && !config.MODEL_API_KEY.isEmpty()));
    body.put("instantClassifierConfigured", access(req) && classifier.configured());
    body.put("searchProvider", config.SEARCH_PROVIDER);
    body.put("persistent", config.hasDatabase());
    body.put("session", session);
    return body;
  }

  @PostMapping("/api/access")
  public ResponseEntity<Map<String, Object>> access(@RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    limiter.check("access:" + ip(req, config), 10, 900_000L, "Too many access attempts. Try again later.");
    String token = Validators.tokenInput(body);
    if (config.APP_ACCESS_TOKEN != null && !config.APP_ACCESS_TOKEN.isEmpty()
        && !SecurityFilter.constantTimeEquals(token, config.APP_ACCESS_TOKEN)) {
      throw new AppError(401, "Incorrect app password.");
    }
    String cookieValue = SecurityFilter.sha256(config.APP_ACCESS_TOKEN + ":" + req.getAttribute("ownerToken"));
    return ResponseEntity.ok()
        .header("Set-Cookie", SecurityFilter.cookieHeader("fairbuy_access", cookieValue,
            7 * 86400, "/", "Lax", config.isProduction()))
        .body(Map.of("ok", true));
  }

  @PostMapping("/api/location/reverse")
  public ShoppingLocation reverseLocation(@RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    limiter.check("location:" + ip(req, config), 20, 3_600_000L,
        "Location lookup limit reached. Please set your location manually.");
    double[] coords = Validators.coordinates(body);
    return locations.reverse(coords[0], coords[1]);
  }

  @PostMapping("/api/instant-classifier")
  public com.fairbuy.core.InstantClassification instantClassifier(
      @RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    limiter.check("classifier-owner:" + owner(req), 20, 60_000L,
        "Preview limit reached. You can still send your message.", "CLASSIFIER_LIMIT");
    limiter.check("classifier-ip:" + ip(req, config), 200, 86_400_000L,
        "Daily preview limit reached for this network. You can still send your message.", "CLASSIFIER_LIMIT");
    String text = Validators.instantInput(body);
    ShoppingSession latest = service.store.latest(owner(req));
    if (latest != null) {
      return service.usage.capture(latest.id, "preview", null,
          () -> classifier.classify(owner(req), text, null));
    }
    return classifier.classify(owner(req), text, null);
  }

  // ---- sessions ----

  @PostMapping("/api/sessions")
  public ResponseEntity<ShoppingSession> createSession(
      @RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    aiLimits(req);
    ShoppingLocation location = Validators.optionalLocation(body);
    ShoppingSession session = service.create(owner(req), location);
    return ResponseEntity.status(HttpStatus.CREATED).body(current(session));
  }

  @GetMapping("/api/sessions/{id}")
  public ShoppingSession getSession(@PathVariable String id, HttpServletRequest req) {
    return current(service.store.get(requireSessionId(id), owner(req)));
  }

  @DeleteMapping("/api/sessions/{id}")
  public ResponseEntity<Void> archiveSession(@PathVariable String id, HttpServletRequest req) {
    service.store.archive(requireSessionId(id), owner(req));
    return ResponseEntity.noContent().build();
  }

  @PatchMapping("/api/sessions/{id}/location")
  public ShoppingSession locate(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                                HttpServletRequest req) {
    var parsed = Validators.locationInput(body, true);
    return current(service.locate(requireSessionId(id), owner(req), parsed.location(), parsed.onlyIfMissing()));
  }

  @PostMapping("/api/sessions/{id}/ask")
  public ShoppingSession ask(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                             HttpServletRequest req) {
    String message = Validators.messageInput(body);
    dailyAiLimits(req);
    return current(service.message(requireSessionId(id), owner(req), "ask", message));
  }

  @PostMapping("/api/sessions/{id}/configure/chat")
  public ShoppingSession configureChat(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                                       HttpServletRequest req) {
    String message = Validators.messageInput(body);
    dailyAiLimits(req);
    return current(service.message(requireSessionId(id), owner(req), "configure", message));
  }

  @PutMapping("/api/sessions/{id}/configure")
  public ShoppingSession configure(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                                   HttpServletRequest req) {
    ShoppingConfig parsed = Validators.config(body);
    return current(service.configure(requireSessionId(id), owner(req), parsed));
  }

  @PostMapping("/api/sessions/{id}/discovery")
  public ResponseEntity<ShoppingSession> discovery(@PathVariable String id, HttpServletRequest req) {
    dailyAiLimits(req);
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .body(current(service.discover(requireSessionId(id), owner(req))));
  }

  @PostMapping("/api/sessions/{id}/learn")
  public ResponseEntity<ShoppingSession> learn(@PathVariable String id,
      @RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    var parsed = Validators.learnInput(body);
    dailyAiLimits(req);
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .body(current(service.learn(requireSessionId(id), owner(req), parsed)));
  }

  @DeleteMapping("/api/sessions/{id}/learn/{feedbackId}")
  public ResponseEntity<ShoppingSession> undo(@PathVariable String id, @PathVariable String feedbackId,
      HttpServletRequest req) {
    Validators.requireUuid(feedbackId);
    dailyAiLimits(req);
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .body(current(service.undo(requireSessionId(id), owner(req), feedbackId)));
  }

  @PostMapping("/api/sessions/{id}/select")
  public ShoppingSession select(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                                HttpServletRequest req) {
    String productId = Validators.productIdInputLoose(body);
    return current(service.select(requireSessionId(id), owner(req), productId));
  }

  @PostMapping("/api/sessions/{id}/sellers")
  public ResponseEntity<ShoppingSession> sellers(@PathVariable String id,
      @RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    String productId = Validators.productIdInput(body);
    dailyAiLimits(req);
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .body(current(service.findSellers(requireSessionId(id), owner(req), productId)));
  }

  @PostMapping("/api/sessions/{id}/missing")
  public ShoppingSession missing(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                                 HttpServletRequest req) {
    String query = Validators.queryInput(body);
    return current(service.explainMissing(requireSessionId(id), owner(req), query));
  }

  @PatchMapping("/api/sessions/{id}/stage")
  public ShoppingSession stage(@PathVariable String id, @RequestBody(required = false) JsonNode body,
                               HttpServletRequest req) {
    String stage = Validators.stageInput(body);
    return current(service.navigate(requireSessionId(id), owner(req), stage));
  }

  // ---- images & client events ----

  private ResponseEntity<byte[]> sendImage(DiagnosticEvent.Scope scope, java.util.function.Supplier<PublicImage> load,
                                           long maxAge, boolean errorsOnly, HttpServletRequest req) {
    req.setAttribute("traceId", scope.traceId);
    PublicImage image = service.diagnostics.capture(scope, () -> {
      long started = System.currentTimeMillis();
      String operation = errorsOnly ? "proxy" : "recovery";
      DiagnosticStore.record("image.request.started", "info", Logger.fields("operation", operation));
      try {
        PublicImage loaded = load.get();
        if (loaded == null) throw new AppError(404, "Image not available.", "IMAGE_UNAVAILABLE");
        DiagnosticStore.record("image.request.completed", "info", Logger.fields("operation", operation,
            "available", true, "status", 200, "durationMs", (int) (System.currentTimeMillis() - started)));
        return loaded;
      } catch (AppError e) {
        DiagnosticStore.record("image.request.completed", "warn", Logger.fields("operation", operation,
            "available", false, "status", e.status, "reason", "unavailable",
            "durationMs", (int) (System.currentTimeMillis() - started)));
        throw e;
      } catch (RuntimeException e) {
        DiagnosticStore.record("image.request.completed", "error", Logger.fields("operation", operation,
            "available", false, "status", 500, "reason", "unexpected",
            "durationMs", (int) (System.currentTimeMillis() - started)));
        throw e;
      }
    }, errorsOnly);
    return ResponseEntity.ok()
        .header("X-Trace-Id", scope.traceId)
        .contentType(MediaType.parseMediaType(image.contentType()))
        .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(image.body().length))
        .header(HttpHeaders.CACHE_CONTROL, "private, max-age=" + maxAge)
        .body(image.body());
  }

  @GetMapping("/api/sessions/{id}/products/{productId}/image")
  public ResponseEntity<byte[]> productImage(@PathVariable String id, @PathVariable String productId,
      @RequestParam(required = false) String traceId, HttpServletRequest req) {
    String pid = Validators.productIdParam(productId);
    String trace = traceId == null ? UUID.randomUUID().toString() : validatedTraceId(traceId);
    ShoppingSession session = service.store.get(requireSessionId(id), owner(req));
    com.fairbuy.core.DiscoveryRound round = null;
    com.fairbuy.core.Product product = null;
    for (int i = session.rounds.size() - 1; i >= 0 && product == null; i--) {
      for (com.fairbuy.core.Product p : session.rounds.get(i).products) {
        if (p.id.equals(pid)) { round = session.rounds.get(i); product = p; break; }
      }
    }
    if (product == null) throw new AppError(404, "Product not found.");
    com.fairbuy.core.Product found = product;
    DiagnosticEvent.Scope scope = new DiagnosticEvent.Scope(trace, "server", session.id, round.id, pid);
    return sendImage(scope, () -> productImages.get(found), 3600, false, req);
  }

  private static String validatedTraceId(String traceId) {
    try { return UUID.fromString(traceId).toString(); }
    catch (Exception e) { throw new Validators.InvalidInput("traceId"); }
  }

  @GetMapping("/api/image")
  public ResponseEntity<byte[]> imageProxy(@RequestParam Map<String, String> params, HttpServletRequest req) {
    Set<String> allowed = Set.of("url", "traceId", "sessionId", "productId");
    for (String key : params.keySet()) {
      if (!allowed.contains(key)) throw new Validators.InvalidInput("query");
    }
    String url = params.get("url");
    if (url == null || url.length() > 2000) throw new Validators.InvalidInput("url");
    String suppliedTrace = params.get("traceId") != null ? validatedTraceId(params.get("traceId")) : null;
    String sessionId = params.get("sessionId");
    String productId = params.get("productId");
    if (sessionId != null) Validators.requireUuid(sessionId);
    if (productId != null) {
      Validators.productIdParam(productId);
      if (!productId.matches("^[\\w-]+$")) throw new Validators.InvalidInput("productId");
    }
    if ((sessionId == null) != (productId == null)) throw new Validators.InvalidInput("sessionId/productId pair");
    if (Links.safeUrl(url) == null) throw new AppError(400, "Invalid image URL.");
    String roundId = null;
    if (sessionId != null) {
      ShoppingSession session = service.store.get(sessionId, owner(req));
      for (int i = session.rounds.size() - 1; i >= 0; i--) {
        boolean matches = session.rounds.get(i).products.stream()
            .anyMatch(p -> p.id.equals(productId) && url.equals(p.imageUrl));
        if (matches) { roundId = session.rounds.get(i).id; break; }
      }
      if (roundId == null) throw new AppError(404, "Product image not found.");
    }
    String trace = suppliedTrace != null ? suppliedTrace : UUID.randomUUID().toString();
    DiagnosticEvent.Scope scope = new DiagnosticEvent.Scope(trace, "server", sessionId, roundId, productId);
    return sendImage(scope, () -> imageProxy.getPublicImage(url, null, null), 86400, true, req);
  }

  @PostMapping("/api/client-events")
  public ResponseEntity<Void> clientEvents(@RequestBody(required = false) JsonNode body, HttpServletRequest req) {
    limiter.check("client-events:" + ip(req, config), 30, 60_000L, "Too many requests. Please try again later.");
    Validators.ClientEvent event = Validators.clientEvent(body);
    String traceId = event.traceId() != null ? event.traceId() : UUID.randomUUID().toString();
    DiagnosticEvent e = new DiagnosticEvent();
    e.traceId = traceId;
    e.source = "browser";
    if ("image_unavailable".equals(event.kind())) {
      ShoppingSession session = service.store.get(event.sessionId(), owner(req));
      com.fairbuy.core.DiscoveryRound round = null;
      for (int i = session.rounds.size() - 1; i >= 0; i--) {
        if (session.rounds.get(i).products.stream().anyMatch(p -> p.id.equals(event.productId()))) {
          round = session.rounds.get(i);
          break;
        }
      }
      if (round == null) throw new AppError(404, "Product not found.");
      e.sessionId = session.id;
      e.roundId = round.id;
      e.productId = event.productId();
      e.event = "client.image_unavailable";
      e.level = "error";
      e.details = Map.of();
    } else {
      ShoppingSession session = event.sessionId() != null ? service.store.get(event.sessionId(), owner(req)) : null;
      e.sessionId = session != null ? session.id : null;
      e.roundId = session != null && !session.rounds.isEmpty()
          ? session.rounds.get(session.rounds.size() - 1).id : null;
      e.productId = null;
      e.event = "runtime_error".equals(event.kind()) ? "client.runtime_error" : "client.unhandled_rejection";
      e.level = "error";
      e.details = event.details();
    }
    service.diagnostics.recordEvent(e);
    var fields = new java.util.LinkedHashMap<String, Object>();
    fields.put("kind", event.kind());
    fields.put("traceId", traceId);
    if (event.sessionId() != null) fields.put("sessionId", event.sessionId());
    if (event.productId() != null) fields.put("productId", event.productId());
    fields.putAll(event.details());
    Logger.warn("client.error", fields);
    return ResponseEntity.noContent().header("X-Trace-Id", traceId).build();
  }

  @SuppressWarnings("unused")
  private static final Set<String> UNUSED = Set.of();
  @SuppressWarnings("unused")
  private static String unusedInstant() { return Instant.now().toString(); }
}
