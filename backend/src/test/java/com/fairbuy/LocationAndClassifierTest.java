package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import com.fairbuy.ai.IllustrationClassifier;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Settings;
import com.fairbuy.core.Product;
import com.fairbuy.service.LocationResolver;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LocationAndClassifierTest {
  private HttpServer server;
  private String nominatimBody;
  private int nominatimStatus = 200;
  private String lastQuery;
  private final AtomicInteger nominatimCalls = new AtomicInteger();

  @BeforeEach
  void start() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    server.createContext("/reverse", exchange -> {
      nominatimCalls.incrementAndGet();
      lastQuery = exchange.getRequestURI().getRawQuery();
      byte[] body = (nominatimBody == null ? "{}" : nominatimBody).getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(nominatimStatus, body.length);
      try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
    });
    server.createContext("/ai/", exchange -> {
      byte[] req = exchange.getRequestBody().readAllBytes();
      byte[] body = ("{\"success\":true,\"result\":{\"response\":\"{\\\"illustration\\\":\\\"laptop\\\"}\",\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}}")
          .getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(200, body.length);
      try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
    });
    server.start();
  }

  @AfterEach
  void stop() { if (server != null) server.stop(0); }

  private String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

  @Test
  void reverseGeocodeRoundsCoordinatesAndCaches() {
    nominatimBody = "{\"address\":{\"country_code\":\"it\",\"city\":\"Milan\"}}";
    var resolver = new LocationResolver(HttpClient.newHttpClient(), base() + "/reverse");
    var loc = resolver.reverse(45.464203, 9.189982);
    assertEquals("IT", loc.country);
    assertEquals("Milan", loc.city);
    assertEquals("EUR", loc.currency);
    assertTrue(lastQuery.contains("lat=45.46"), lastQuery);
    assertTrue(lastQuery.contains("lon=9.19"), lastQuery);
    // Cached: no second upstream call (and no 1 req/s busy error for repeats).
    var again = resolver.reverse(45.461, 9.191);
    assertEquals("Milan", again.city);
    assertEquals(1, nominatimCalls.get());
  }

  @Test
  void reverseGeocodeFailuresAreGeneric503() {
    nominatimStatus = 500;
    var resolver = new LocationResolver(HttpClient.newHttpClient(), base() + "/reverse");
    var error = assertThrows(AppError.class, () -> resolver.reverse(45.46, 9.19));
    assertEquals(503, error.status);
    assertFalse(error.getMessage().contains("500"));
  }

  @Test
  void reverseGeocodeBusyReturns503() {
    nominatimBody = "{\"address\":{\"country_code\":\"it\",\"town\":\"Ivrea\"}}";
    var resolver = new LocationResolver(HttpClient.newHttpClient(), base() + "/reverse");
    resolver.reverse(45.46, 9.19);
    // Different coordinates within the 1.1s window -> busy (deterministic: second call differs).
    var error = assertThrows(AppError.class, () -> resolver.reverse(40.0, 14.0));
    assertEquals(503, error.status);
    assertTrue(error.getMessage().contains("busy"));
  }

  @Test
  void illustrationClassifierDisabledReturnsProductsUnchanged() {
    var config = TestSettings.fromMap(Map.of("FAIRBUY_MODE", "live", "NODE_ENV", "test"));
    var classifier = new IllustrationClassifier(config, HttpClient.newHttpClient(),
        base() + "/ai/%s/%s", null);
    Product p = new Product();
    p.id = "p1";
    p.name = "Mystery Device 3000";
    var out = classifier.enrich("session-1", List.of(p), "gadget");
    assertEquals(1, out.size());
    assertNull(out.get(0).illustration);
  }

  @Test
  void illustrationClassifierUsesCloudflareModelChoice() {
    var config = TestSettings.fromMap(Map.of(
        "FAIRBUY_MODE", "live", "NODE_ENV", "test",
        "ILLUSTRATION_CLASSIFIER_PROVIDER", "cloudflare",
        "ILLUSTRATION_CLASSIFIER_MODEL", "@cf/ibm-granite/granite-4.0-h-micro",
        "CLOUDFLARE_ACCOUNT_ID", "a".repeat(32),
        "CLOUDFLARE_API_TOKEN", "test-token"));
    var classifier = new IllustrationClassifier(config, HttpClient.newHttpClient(),
        base() + "/ai/%s/run/%s", null);
    Product p = new Product();
    p.id = "p1";
    p.name = "Mystery Device 3000";
    p.offers = List.of();
    var out = classifier.enrich("session-1", List.of(p), "gadget");
    assertNotNull(out.get(0).illustration);
    assertEquals("laptop", out.get(0).illustration.slug);
  }

  @Test
  void illustrationClassifierDeterministicAliasSkipsProvider() {
    var config = TestSettings.fromMap(Map.of(
        "FAIRBUY_MODE", "live", "NODE_ENV", "test",
        "ILLUSTRATION_CLASSIFIER_PROVIDER", "cloudflare",
        "CLOUDFLARE_ACCOUNT_ID", "a".repeat(32),
        "CLOUDFLARE_API_TOKEN", "test-token"));
    var classifier = new IllustrationClassifier(config, HttpClient.newHttpClient(),
        base() + "/ai/%s/run/%s", null);
    Product p = new Product();
    p.id = "p1";
    p.name = "Gaming Laptop Pro";
    var out = classifier.enrich("session-1", List.of(p), "laptop");
    // Deterministic alias already resolves, so no provider decoration is applied.
    assertNull(out.get(0).illustration);
  }
}
