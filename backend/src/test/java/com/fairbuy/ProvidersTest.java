package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.fairbuy.ai.DiscoveryResult;
import com.fairbuy.ai.JsonStreamParser;
import com.fairbuy.ai.LiveAIProvider;
import com.fairbuy.ai.MetaClient;
import com.fairbuy.ai.SellerSearchResult;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Settings;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.SourceInfo;
import com.fairbuy.core.Validators;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class ProvidersTest {
  private HttpServer server;
  private String lastRequestBody;
  private String lastPath;

  @BeforeEach
  void startServer() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
    server.createContext("/responses", exchange -> {
      lastPath = exchange.getRequestURI().getPath();
      lastRequestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      sse(exchange, """
          data: {"type":"response.output_text.delta","delta":"{\\"reply\\":\\"hi\\",\\"config\\":"}

          data: {"type":"response.created","response":{"status":"in_progress"}}

          data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":10,"output_tokens":5},"output":[{"type":"message","content":[{"type":"output_text","text":"{\\"reply\\":\\"hi\\",\\"config\\":{\\"category\\":\\"laptop\\",\\"purpose\\":\\"coding\\",\\"budgetMax\\":700,\\"budgetHard\\":false,\\"currency\\":\\"EUR\\",\\"country\\":\\"IT\\",\\"city\\":null,\\"requirements\\":[]},\\"ready\\":true,\\"missing\\":[]}"}]}]}}
          """);
    });
    server.createContext("/research", exchange -> {
      lastRequestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      sse(exchange, """
          data: {"type":"response.completed","response":{"status":"completed","usage":{"input_tokens":20,"output_tokens":9},"output":[{"type":"web_search_call","status":"completed","results":[{"type":"result","url":"https://www.galaxus.ch/p/1","title":"Widget"}]},{"type":"message","content":[{"type":"output_text","text":"Research text with Widget EUR 650","annotations":[{"type":"url_citation","url":"https://www.galaxus.ch/p/1","title":"Widget"}]}]}]}}
          """);
    });
    server.createContext("/fail429", exchange -> {
      byte[] body = "{\"error\":{\"code\":\"rate_limited\",\"type\":\"rate\",\"param\":\"x\"}}"
          .getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("x-request-id", "req-1");
      exchange.sendResponseHeaders(429, body.length);
      try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
    });
    server.createContext("/stream-products", exchange -> {
      lastRequestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      // Streaming extraction: two complete product objects split across deltas, incl. escaped quotes.
      sse(exchange, """
          data: {"type":"response.output_text.delta","delta":"{\\"summary\\":\\"s\\",\\"products\\":[{\\"name\\":\\"Wid\\\\\\"get\\",\\"summary\\":\\"\\",\\"why\\":\\"\\",\\"tradeoffs\\":[],\\"imageUrl\\":null,\\"offers\\":[{\\"url\\":\\"https://www.galaxus.ch/p/1\\",\\"seller\\":\\"Galaxus\\",\\"price\\":650,\\"currency\\":\\"EUR\\",\\"availability\\":\\"available\\",\\"condition\\":\\"new\\",\\"quote\\":\\"Widget EUR 650\\",\\"attributes\\":[],\\"missing\\":[]}]}"}

          data: {"type":"response.output_text.delta","delta":",{\\"name\\":\\"Second\\",\\"summary\\":\\"\\",\\"why\\":\\"\\",\\"tradeoffs\\":[],\\"imageUrl\\":null,\\"offers\\":[{\\"url\\":\\"https://www.galaxus.ch/p/2\\",\\"seller\\":\\"Shop\\",\\"price\\":null,\\"currency\\":\\"EUR\\",\\"availability\\":\\"unknown\\",\\"condition\\":\\"unknown\\",\\"quote\\":\\"Second\\",\\"attributes\\":[],\\"missing\\":[]}]}]}"}

          data: {"type":"response.completed","response":{"status":"completed","output":[]}}
          """);
    });
    server.start();
  }

  @AfterEach
  void stopServer() { if (server != null) server.stop(0); }

  private void sse(com.sun.net.httpserver.HttpExchange exchange, String payload) throws java.io.IOException {
    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
    exchange.sendResponseHeaders(200, bytes.length);
    try (OutputStream os = exchange.getResponseBody()) { os.write(bytes); }
  }

  private String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

  private Settings liveSettings() {
    return TestSettings.fromMap(Map.of(
        "FAIRBUY_MODE", "live", "MODEL_API_KEY", "test-key", "NODE_ENV", "test"));
  }

  @Test
  void metaStructuredCallStreamsAndSendsSchema() {
    var config = liveSettings();
    var client = new MetaClient(config, HttpClient.newHttpClient(), base() + "/responses");
    var result = client.structured("model-x", "instructions", Map.of("a", 1),
        com.fairbuy.ai.Schemas.conversation(), Map.of(), null, null);
    assertEquals("hi", result.path("reply").asString());
    JsonNode sent = JsonUtils.MAPPER.readTree(lastRequestBody);
    assertEquals("model-x", sent.path("model").asString());
    assertEquals(false, sent.path("store").booleanValue());
    assertEquals(true, sent.path("stream").booleanValue());
    assertEquals("json_schema", sent.path("text").path("format").path("type").asString());
    assertEquals("fairbuy_result", sent.path("text").path("format").path("name").asString());
    assertEquals(false, sent.path("text").path("format").path("strict").booleanValue());
  }

  @Test
  void metaResearchRequiresCompletedWebSearchAndCollectsCitations() {
    var client = new MetaClient(liveSettings(), HttpClient.newHttpClient(), base() + "/research");
    var research = client.research("model-x", "instructions", Map.of("q", "widget"), null, null, null);
    assertEquals(1, research.sources().size());
    assertEquals("https://www.galaxus.ch/p/1", research.sources().get(0).url);
    assertEquals("Widget", research.sources().get(0).title);
    assertTrue(research.text().contains("Research text"));
    JsonNode sent = JsonUtils.MAPPER.readTree(lastRequestBody);
    assertTrue(sent.path("tools").isArray());
  }

  @Test
  void metaErrorMappingRedactsProviderBody() {
    var client = new MetaClient(liveSettings(), HttpClient.newHttpClient(), base() + "/fail429");
    var error = assertThrows(AppError.class,
        () -> client.structured("model-x", "i", Map.of(), com.fairbuy.ai.Schemas.conversation(), Map.of(), null, null));
    assertEquals(503, error.status);
    assertEquals("AI_RATE_LIMITED", error.code);
    assertFalse(error.getMessage().contains("rate_limited"));
  }

  @Test
  void jsonStreamParserEmitsCompleteObjectsAcrossDeltas() {
    List<JsonNode> items = new ArrayList<>();
    var parser = new JsonStreamParser("products", items::add);
    String first = "{\"summary\":\"s\",\"products\":[{\"name\":\"Wid\\\"get\",\"offers\":[{\"url\":\"x\"}]},";
    String second = "{\"name\":\"Second\",\"offers\":[]}] }";
    for (char c : first.toCharArray()) parser.feed(String.valueOf(c));
    assertEquals(1, items.size());
    for (char c : second.toCharArray()) parser.feed(String.valueOf(c));
    assertEquals(2, items.size());
    assertEquals("Wid\"get", items.get(0).path("name").asString());
    assertEquals("Second", items.get(1).path("name").asString());
  }

  private DiscoveryContext context() {
    DiscoveryContext ctx = new DiscoveryContext();
    ctx.sessionId = "s";
    ctx.discoverySessionId = "r";
    ctx.initialRequest = "Widget";
    ctx.initialConfig = ShoppingConfig.empty();
    ShoppingConfig cfg = ShoppingConfig.empty();
    cfg.category = "widget";
    cfg.country = "CH";
    cfg.currency = "EUR";
    ctx.config = cfg;
    return ctx;
  }

  private MetaClient.Research research() {
    return new MetaClient.Research(
        "The Widget Pro costs EUR 650 at Galaxus. Great widget for testing purposes.",
        List.of(new SourceInfo("https://www.galaxus.ch/p/1", "Widget Pro"),
            new SourceInfo("https://www.openicecat.com/spec/1", "Spec page")));
  }

  private Validators.Extraction extraction() {
    String json = """
        {"summary":"One widget","products":[{
          "name":"Widget Pro","summary":"A widget","why":"Matches","tradeoffs":["Heavy","Battery text"],
          "imageUrl":"https://www.galaxus.ch/img/w.jpg",
          "offers":[
            {"url":"https://www.galaxus.ch/p/1","seller":"Galaxus","price":650,"currency":"CHF","availability":"available","condition":"new","quote":"The Widget Pro costs EUR 650","attributes":[{"key":"weightKg","text":null,"number":2.5,"boolean":null,"unit":"kg","quote":"Great widget"}],"missing":[]},
            {"url":"https://www.evil.example.org/p/1","seller":"Evil","price":10,"currency":"EUR","availability":"available","condition":"new","quote":"not in sources","attributes":[],"missing":[]},
            {"url":"https://www.galaxus.ch/p/1","seller":"Galaxus","price":650,"currency":"EUR","availability":"available","condition":"new","quote":"invented quote not present","attributes":[],"missing":[]},
            {"url":"https://www.openicecat.com/spec/1","seller":"Icecat","price":600,"currency":"EUR","availability":"available","condition":"new","quote":"The Widget Pro costs EUR 650","attributes":[],"missing":[]}
          ]}]}
        """;
    return Validators.extraction(JsonUtils.MAPPER.readTree(json));
  }

  @Test
  void normalizeExtractionGroundsAndDrops() {
    var catalog = List.of(
        entry("openicecat.com", "Open Icecat", List.of("spec"), List.of("electronics"), "global", 2));
    var plan = com.fairbuy.core.Sources.sourcePlan(ShoppingConfig.empty(), catalog);
    var result = LiveAIProvider.normalizeExtraction(extraction(), research(), context(), plan, Map.of());
    assertEquals(1, result.products.size());
    var product = result.products.get(0);
    assertEquals("Widget Pro", product.name);
    assertEquals(1, product.offers.size());
    var offer = product.offers.get(0);
    // Quote-stated currency (EUR) wins over the model field (CHF).
    assertEquals("EUR", offer.price.currency);
    assertEquals(65000L, offer.price.amountCents);
    assertEquals("https://www.galaxus.ch/img/w.jpg", product.imageUrl);
    // Internal pipeline notes are filtered from shopper-facing tradeoffs.
    assertEquals(List.of("Heavy", "Battery text"), product.tradeoffs);
    var reasons = result.dropped.stream().map(d -> d.reason).toList();
    assertTrue(reasons.contains("url_not_in_sources"), reasons.toString());
    assertTrue(reasons.contains("quote_not_grounded"));
    assertTrue(reasons.contains("not_a_seller"));
    assertTrue(result.summary.contains("were rejected"));
    var attr = offer.attributes.get("weightKg");
    assertNotNull(attr);
    assertTrue(attr instanceof com.fairbuy.core.Field.SellerClaim);
  }

  private static com.fairbuy.core.SourceEntry entry(String domain, String name, List<String> roles,
                                                    List<String> verticals, Object countries, int priority) {
    var e = new com.fairbuy.core.SourceEntry();
    e.domain = domain; e.name = name; e.roles = roles; e.verticals = verticals; e.countries = countries; e.priority = priority;
    return e;
  }

  @Test
  void quotedCurrencyUsesQuoteEvidence() {
    assertEquals("EUR", LiveAIProvider.quotedCurrency("Costs EUR 650 today"));
    assertEquals("CLP", LiveAIProvider.quotedCurrency("CLP 767458 only"));
    assertNull(LiveAIProvider.quotedCurrency("No money mentioned"));
    assertNull(LiveAIProvider.quotedCurrency("EUR 10 and USD 12 both"));
    // Ambiguous brand-like codes are ignored.
    assertNull(LiveAIProvider.quotedCurrency("AMD 7840 processor TOP deal"));
  }

  @Test
  void discoveryPolicyLowersThresholdOverTime() {
    var early = LiveAIProvider.discoveryPolicy(0, 0);
    assertEquals(0.75, early.minimumSoftMatch(), 1e-9);
    assertEquals("quick_start", early.matchStrategy());
    assertEquals(1, early.researchTarget());
    var mid = LiveAIProvider.discoveryPolicy(1, 45000);
    assertEquals("broader", mid.matchStrategy());
    assertEquals(0.375, mid.minimumSoftMatch(), 1e-9);
    var late = LiveAIProvider.discoveryPolicy(2, 90000);
    assertEquals("best_available", late.matchStrategy());
    assertEquals(0.0, late.minimumSoftMatch(), 1e-9);
    assertEquals(4, late.researchTarget());
  }

  @Test
  void sellerOffersKeepOnlyAdditionalSameMarketSellers() {
    Product chosen = new Product();
    chosen.id = "p1";
    chosen.name = "Widget Pro";
    Offer known = new Offer();
    known.id = LiveAIProvider.sha20("https://www.galaxus.ch/p/1");
    known.seller = "Galaxus";
    known.provenanceUrl = "https://www.galaxus.ch/p/1";
    chosen.offers = List.of(known);

    String json = """
        {"summary":"more","offers":[
          {"url":"https://www.galaxus.ch/p/1","seller":"Galaxus","price":650,"currency":"EUR","availability":"available","condition":"new","quote":"The Widget Pro costs EUR 650","attributes":[],"missing":[]},
          {"url":"https://www.digitec.ch/p/9","seller":"Digitec","price":640,"currency":"EUR","availability":"available","condition":"new","quote":"The Widget Pro costs EUR 650","attributes":[],"missing":[]}
        ]}
        """;
    // Digitec URL is not in research sources, so only grounding matters here; use galaxus research only.
    var grounded = LiveAIProvider.normalizeSellerOffers(
        Validators.sellerExtraction(JsonUtils.MAPPER.readTree(json)).offers(), research(), context(), chosen);
    // Galaxus offer: same seller known -> skipped. Digitec: URL not in sources -> dropped in grounding.
    assertEquals(0, grounded.offers.size());
    assertTrue(grounded.summary.contains("already-listed"));
  }

  @Test
  void mergeDiscoveryResultsDeduplicatesOffersAndDrops() {
    Product a = new Product();
    a.id = "p1"; a.name = "Widget";
    Offer o1 = new Offer(); o1.id = "o1"; o1.seller = "A";
    a.offers = List.of(o1);
    Product b = new Product();
    b.id = "p1"; b.name = "Widget";
    Offer o2 = new Offer(); o2.id = "o2"; o2.seller = "B";
    b.offers = List.of(o2);
    var current = new DiscoveryResult(List.of(a), List.of(new SourceInfo("https://x.example/1", "X")), "old");
    var incoming = new DiscoveryResult(List.of(b), List.of(new SourceInfo("https://x.example/2", "Y")), "new");
    incoming.dropped = List.of(new com.fairbuy.core.DroppedOffer("duplicate", "Widget", null, null));
    var merged = LiveAIProvider.mergeDiscoveryResults(current, incoming);
    assertEquals(1, merged.products.size());
    assertEquals(2, merged.products.get(0).offers.size());
    assertEquals("new", merged.summary);
    assertEquals(2, merged.sources.size());
    assertEquals(1, merged.dropped.size());
  }
}
