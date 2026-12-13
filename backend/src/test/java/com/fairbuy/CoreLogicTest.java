package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import com.fairbuy.ai.DemoAIProvider;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.DiscoveryRound;
import com.fairbuy.core.DroppedOffer;
import com.fairbuy.core.Feedback;
import com.fairbuy.core.InstantClassification;
import com.fairbuy.core.InstantGrounding;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Missing;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.Shopping;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.SourceEntry;
import com.fairbuy.core.SourceInfo;
import com.fairbuy.core.Sources;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class CoreLogicTest {
  static DiscoveryContext context;
  static List<Product> fixtures;
  static List<Product> catalog;

  @BeforeAll
  static void setup() {
    context = new DiscoveryContext();
    context.sessionId = "s";
    context.discoverySessionId = "r";
    context.initialRequest = "Laptop";
    context.initialConfig = ShoppingConfig.empty();
    ShoppingConfig cfg = ShoppingConfig.empty();
    cfg.category = "laptop";
    cfg.purpose = "coding";
    cfg.country = "IT";
    cfg.budgetMax = 700.0;
    cfg.budgetHard = true;
    context.config = cfg;
    fixtures = new DemoAIProvider().discover(context, null, null, null).products;
    catalog = new ArrayList<>();
    for (Product p : fixtures) {
      Product copy = JsonUtils.deepCopy(p);
      for (Offer o : copy.offers) o.mode = "live";
      catalog.add(copy);
    }
  }

  // Helper mirroring the TS test factory (kept simple with explicit parameters).
  private ShoppingSession makeSession(List<Product> products, List<SourceInfo> sources, String status,
                                      List<DroppedOffer> dropped, List<Feedback> feedback) {
    DiscoveryRound round = new DiscoveryRound();
    round.id = "r";
    round.number = 1;
    round.attempt = 1;
    round.trigger = "configure";
    round.status = status;
    round.createdAt = "";
    round.startedAt = null;
    round.finishedAt = null;
    round.durationMs = 1L;
    round.products = products;
    round.sources = sources;
    round.summary = "";
    round.error = null;
    round.context = context;
    round.ranking = Shopping.rankProducts(products, context);
    round.dropped = dropped;
    ShoppingSession s = new ShoppingSession();
    s.id = "s";
    s.version = 1;
    s.mode = "live";
    s.createdAt = "";
    s.updatedAt = "";
    s.stage = "discovery";
    s.askSessionId = "a";
    s.configureSessionId = "c";
    s.config = context.config;
    s.initialConfig = null;
    s.ready = true;
    s.feedback = feedback;
    s.rounds = new ArrayList<>(List.of(round));
    return s;
  }

  private List<SourceInfo> defaultSources() {
    return List.of(new SourceInfo("https://shop.example.org/aster", "Aster 14 laptop"));
  }

  @Test
  void mentionsProductMatchesWordsOrReference() {
    assertTrue(Missing.mentionsProduct("Omega Speedmaster", "Omega Speedmaster Professional Moonwatch"));
    assertTrue(Missing.mentionsProduct("speedmaster", "Omega Speedmaster Professional"));
    assertTrue(Missing.mentionsProduct("the 310.30.42.50.01.001", "Omega 310 30 42 50 01 001 chronograph"));
    assertFalse(Missing.mentionsProduct("Omega Seamaster", "Omega Speedmaster Professional"));
    assertFalse(Missing.mentionsProduct("the", "The laptop"));
  }

  @Test
  void explainMissingShownAndDiscarded() {
    var shown = Missing.explainMissing(makeSession(catalog, defaultSources(), "complete", null, List.of()), "Moss Book 14");
    assertEquals("shown", shown.cause);
    assertEquals("Moss Book 14", shown.product);

    Product vale = catalog.stream().filter(p -> p.name.equals("Vale Pro 14")).findFirst().orElseThrow();
    Feedback fb = new Feedback();
    fb.id = "f";
    fb.productId = vale.id;
    fb.productName = "Vale Pro 14";
    fb.reason = "Too heavy";
    fb.at = "";
    var discarded = Missing.explainMissing(
        makeSession(catalog, defaultSources(), "complete", null, List.of(fb)), "Vale Pro 14");
    assertEquals("discarded", discarded.cause);
    assertEquals(List.of("Your feedback: \u201cToo heavy\u201d"), discarded.reasons);
    assertTrue(discarded.nextSteps.get(0).contains("Undo that feedback"));
  }

  @Test
  void explainMissingExcludedHasReasonsAndSearched() {
    var answer = Missing.explainMissing(makeSession(catalog, defaultSources(), "complete", null, List.of()), "Vale Pro 14");
    assertEquals("excluded", answer.cause);
    assertEquals(List.of("Final listed price does not meet your budget"), answer.reasons);
    assertEquals(List.of("Raise the budget or make it flexible in Configure."), answer.nextSteps);
    assertEquals("Searched 1 page for laptop in IT, prices in EUR, budget up to 700.", answer.searched);
  }

  @Test
  void explainMissingDroppedMentionedNotRetrieved() {
    var dropped = Missing.explainMissing(makeSession(List.of(), defaultSources(), "complete",
        List.of(new DroppedOffer("quote_not_grounded", "Birch 15", "Shop", "shop.example.org")), List.of()), "Birch 15");
    assertEquals("dropped", dropped.cause);
    assertEquals(List.of("Shop: Its quoted evidence was not found on the returned pages"), dropped.reasons);

    assertEquals("mentioned", Missing.explainMissing(makeSession(List.of(), defaultSources(), "complete", null, List.of()), "Aster 14").cause);
    var notRetrieved = Missing.explainMissing(makeSession(List.of(), defaultSources(), "complete", null, List.of()), "Omega Speedmaster");
    assertEquals("not_retrieved", notRetrieved.cause);
    assertTrue(notRetrieved.summary.contains("not found, rather than rejected"));
  }

  @Test
  void explainMissingDemoAndUnknown() {
    var demo = Missing.explainMissing(makeSession(fixtures, List.of(), "complete", null, List.of()), "Omega Speedmaster");
    assertEquals("not_retrieved", demo.cause);
    assertEquals("It is not in the synthetic demo catalog.", demo.summary);
    assertEquals("Checked the synthetic demo catalog for laptop in IT, prices in EUR, budget up to 700.", demo.searched);
    assertEquals("unknown", Missing.explainMissing(makeSession(List.of(), List.of(), "complete", null, List.of()), "Omega Speedmaster").cause);
    var running = Missing.explainMissing(makeSession(List.of(), defaultSources(), "running", null, List.of()), "Omega Speedmaster");
    assertTrue(running.summary.contains("still running"));
    var noRounds = makeSession(List.of(), defaultSources(), "complete", null, List.of());
    noRounds.rounds = new ArrayList<>();
    assertTrue(Missing.explainMissing(noRounds, "Omega Speedmaster").summary.contains("No search has run yet"));
  }

  // ---- sources ----

  private static ShoppingConfig brief(String category, String country) {
    ShoppingConfig c = ShoppingConfig.empty();
    c.category = category;
    c.country = country;
    return c;
  }

  private static SourceEntry entry(String domain, String name, List<String> roles, List<String> verticals,
                                   Object countries, int priority) {
    SourceEntry e = new SourceEntry();
    e.domain = domain;
    e.name = name;
    e.roles = roles;
    e.verticals = verticals;
    e.countries = countries;
    e.priority = priority;
    return e;
  }

  @Test
  void classifyVerticalAcrossLanguages() {
    assertEquals("computers", Sources.classifyVertical(brief("laptop", "IT")));
    assertEquals("electronics", Sources.classifyVertical(brief("smartphone", "IT")));
    assertEquals("food_delivery", Sources.classifyVertical(brief("ristorante", "IT")));
    assertEquals("home", Sources.classifyVertical(brief("K\u00fcche", "DE")));
    assertEquals("fashion", Sources.classifyVertical(brief("scarpe", "IT")));
    assertEquals("watches", Sources.classifyVertical(brief("orologio", "IT")));
    assertEquals("electronics", Sources.classifyVertical(brief("smartwatch", "IT")));
    assertEquals("sports", Sources.classifyVertical(brief("bicicletta", "IT")));
    assertEquals("books", Sources.classifyVertical(brief("libro", "IT")));
    assertEquals("auto", Sources.classifyVertical(brief("pneumatici", "IT")));
    assertEquals("electronics", Sources.classifyVertical(brief("GoPro batteries", "CL")));
    assertEquals("general", Sources.classifyVertical(brief("anything at all", null)));
    assertEquals("general", Sources.classifyVertical(brief(null, null)));
  }

  @Test
  void sourcePlanSelectsSellersAndMarksNonSellers() {
    List<SourceEntry> catalog = List.of(
        entry("digitec.ch", "Digitec", List.of("seller"), List.of("computers"), List.of("CH"), 3),
        entry("ricardo.ch", "Ricardo", List.of("marketplace"), List.of("computers"), List.of("CH"), 2),
        entry("mediaworld.it", "MediaWorld", List.of("seller"), List.of("computers"), List.of("IT"), 3),
        entry("openicecat.com", "Open Icecat", List.of("spec"), List.of("computers"), "global", 2));
    ShoppingConfig laptop = brief("laptop", "CH");
    laptop.purpose = "software development";
    var plan = Sources.sourcePlan(laptop, catalog);
    assertEquals("computers", plan.vertical());
    var domains = plan.sellers().stream().map(Sources.SourceHint::domain).toList();
    assertTrue(domains.containsAll(List.of("digitec.ch", "ricardo.ch")));
    assertFalse(domains.contains("mediaworld.it"));
    assertTrue(plan.specs().stream().map(Sources.SourceHint::domain).toList().contains("openicecat.com"));
    assertTrue(plan.nonSellerDomains().contains("openicecat.com"));
    assertTrue(Sources.isNonSellerHost("https://www.openicecat.com/en/product/1", plan));
    assertFalse(Sources.isNonSellerHost("https://fakeopenicecat.com/en/product/1", plan));
    assertTrue(Sources.isPlannedSellerHost("https://www.digitec.ch/en/s1/product/1", plan));
    assertTrue(Sources.hostInDomains("www.digitec.ch", List.of("digitec.ch")));
    assertFalse(Sources.hostInDomains("notdigitec.ch", List.of("digitec.ch")));
  }

  @Test
  void disabledEntriesKeepRoleSafety() {
    SourceEntry icecat = entry("openicecat.com", "Open Icecat", List.of("spec"), List.of("computers"), "global", 2);
    icecat.enabled = false;
    var plan = Sources.sourcePlan(brief("laptop", "CH"), List.of(icecat));
    assertTrue(plan.specs().isEmpty());
    assertTrue(plan.nonSellerDomains().contains("openicecat.com"));
  }

  @Test
  void sellerMarketsFromCatalogAndDomain() {
    List<SourceEntry> catalog = List.of(
        entry("amazon.de", "Amazon DE", List.of("seller"), List.of("electronics"), List.of("DE", "AT"), 3),
        entry("etsy.com", "Etsy", List.of("marketplace"), List.of("general"), "global", 2));
    var markets = Sources.sellerMarkets(catalog);
    var amazon = Sources.sellerMarketFor("https://www.amazon.de/dp/1", markets);
    assertNotNull(amazon);
    assertEquals(List.of("DE", "AT"), amazon.countries);
    assertEquals("source_catalog", amazon.basis);
    var etsy = Sources.sellerMarketFor("https://www.etsy.com/listing/1", markets);
    assertEquals("global", etsy.countries);
    var de = Sources.sellerMarketFor("https://www.galaxus.de/p/1", Map.of());
    assertEquals(List.of("DE"), de.countries);
    assertEquals("domain", de.basis);
    assertEquals(List.of("GB"), Sources.sellerMarketFor("https://shop.example.co.uk/p/1", Map.of()).countries);
    for (String url : List.of("https://www.ldlc.com/p", "https://shop.io/p", "https://brand.co/p", "not a url")) {
      assertNull(Sources.sellerMarketFor(url, Map.of()), url);
    }
  }

  @Test
  void validateCatalogDuplicatesAndIssues() {
    SourceEntry ok = entry("shop.example-store.ch", "Shop", List.of("seller"), List.of("computers"), List.of("CH"), 3);
    assertEquals(1, Sources.validateSourceCatalog(List.of(ok)).size());
    var dupError = assertThrows(Sources.CatalogValidationException.class,
        () -> Sources.validateSourceCatalog(List.of(ok, JsonUtils.deepCopy(ok))));
    assertTrue(dupError.issues.stream().anyMatch(i -> i.code().equals("duplicate_domain") && i.index() == 1));
    SourceEntry bad = entry("shop.example-store.ch", "Shop", List.of("seller"), List.of("Not A Vertical"), List.of("CH"), 3);
    var badError = assertThrows(Sources.CatalogValidationException.class,
        () -> Sources.validateSourceCatalog(List.of(bad)));
    assertTrue(badError.issues.stream().anyMatch(i -> i.index() == 0 && i.domain().equals("shop.example-store.ch")));
    assertFalse(Sources.validateEntryIssues(entry("not a host", "X", List.of("seller"), List.of("computers"), List.of("CH"), 3)).isEmpty());
    assertFalse(Sources.validateEntryIssues(entry("shop.example.ch", "X", List.of(), List.of("computers"), List.of("CH"), 3)).isEmpty());
  }

  // ---- instant grounding ----

  private static InstantClassification classification(String categoryValue, String categoryEvidence,
      Double budgetAmount, String budgetCurrency, String budgetEvidence,
      String conditionValue, String conditionEvidence) {
    InstantClassification c = new InstantClassification();
    if (categoryValue != null) {
      c.category = new InstantClassification.NamedValue();
      c.category.value = categoryValue;
      c.category.evidence = categoryEvidence;
    }
    if (budgetAmount != null) {
      c.budget = new InstantClassification.Budget();
      c.budget.amount = budgetAmount;
      c.budget.currency = budgetCurrency;
      c.budget.hard = true;
      c.budget.evidence = budgetEvidence;
    }
    if (conditionValue != null) {
      c.condition = new InstantClassification.Condition();
      c.condition.value = conditionValue;
      c.condition.evidence = conditionEvidence;
    }
    return c;
  }

  @Test
  void instantGroundingKeepsOnlyWholeWordEvidence() {
    String draft = "A quiet washing machine under CHF 700";
    var parsed = classification("Washing machine", "washing machine", 700.0, "CHF", "under CHF 700", null, null);
    var grounded = InstantGrounding.ground(parsed, draft);
    assertNotNull(grounded.category);
    assertNotNull(grounded.budget);
    assertEquals("CHF", grounded.budget.currency);

    var ungrounded = InstantGrounding.ground(
        classification("Mac", "machine", 999.0, null, "under CHF 700", null, null), draft);
    assertNull(ungrounded.category);
    assertNull(ungrounded.budget);

    var wrongCurrency = InstantGrounding.ground(
        classification(null, null, 700.0, "USD", "under CHF 700", null, null), draft);
    // Unmarked claimed currency is dropped, then refilled from the evidence (TS behavior).
    assertEquals("CHF", wrongCurrency.budget.currency);

    var filledCurrency = InstantGrounding.ground(
        classification(null, null, 700.0, null, "under CHF 700", null, null), draft);
    assertEquals("CHF", filledCurrency.budget.currency);
  }

  @Test
  void instantGroundingConditionsAndSoftBudget() {
    var parsed = classification("Laptop", "laptop", 700.0, "EUR", "around EUR 700", "used", "used");
    var grounded = InstantGrounding.ground(parsed, "A used laptop, around EUR 700");
    assertNotNull(grounded.condition);
    assertFalse(grounded.budget.hard);

    var badCondition = InstantGrounding.ground(
        classification(null, null, null, null, null, "used", "laptop"), "A used laptop");
    assertNull(badCondition.condition);
  }
}
