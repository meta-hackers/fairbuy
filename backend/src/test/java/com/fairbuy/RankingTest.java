package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.fairbuy.ai.DemoAIProvider;
import com.fairbuy.core.AttrValue;
import com.fairbuy.core.ComparisonResult;
import com.fairbuy.core.Constraint;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.Field;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.Requirement;
import com.fairbuy.core.Shopping;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.Ranking;
import com.fairbuy.core.SellerMarket;
import com.fairbuy.core.SourceInfo;
import com.fairbuy.core.JsonUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class RankingTest {
  static DiscoveryContext context;
  static List<Offer> offers;

  @BeforeAll
  static void setup() {
    context = new DiscoveryContext();
    context.sessionId = "test";
    context.discoverySessionId = "round-1";
    context.initialRequest = "Laptop";
    context.initialConfig = ShoppingConfig.empty();
    ShoppingConfig cfg = ShoppingConfig.empty();
    cfg.category = "laptop";
    cfg.country = "IT";
    cfg.purpose = "Coding";
    cfg.budgetMax = 700.0;
    context.config = cfg;
    var discovered = new DemoAIProvider().discover(context, null, null, null);
    offers = discovered.products.stream().flatMap(p -> p.offers.stream()).toList();
  }

  private static Offer clone(Offer o) { return JsonUtils.deepCopy(o); }

  private ComparisonResult rank(List<Offer> items, boolean hard) {
    List<Constraint> constraints = new ArrayList<>(Shopping.constraintsFor(
        withBudgetHard(context.config, hard)));
    constraints.add(new Constraint("ramGb", ">=", 16, hard));
    var spec = new Shopping.CategorySpec("laptop", List.of(new Shopping.CategorySpec.Attr("ramGb", "GB")));
    return Ranking.rankOffers(items, constraints, spec, "EUR", null);
  }

  private static ShoppingConfig withBudgetHard(ShoppingConfig c, boolean hard) {
    ShoppingConfig copy = JsonUtils.deepCopy(c);
    copy.budgetHard = hard;
    return copy;
  }

  @Test
  void excludesFailedHardConstraintsBeforeScoring() {
    var result = rank(offers, true);
    assertEquals(4, result.excluded.size());
    assertTrue(result.ranked.stream().allMatch(r -> r.price.cents != null && r.price.cents <= 70000));
  }

  @Test
  void keepsSoftMismatchesAsTradeoffs() {
    assertEquals(offers.size(), rank(offers, false).ranked.size());
  }

  @Test
  void isIndependentOfInputOrder() {
    List<Offer> reversed = new ArrayList<>(offers);
    java.util.Collections.reverse(reversed);
    assertEquals(ids(rank(offers, true)), ids(rank(reversed, true)));
    assertEquals(rank(offers, true).ranked.get(0).score, rank(reversed, true).ranked.get(0).score);
  }

  private static List<String> ids(ComparisonResult r) {
    return r.ranked.stream().map(x -> x.offerId).toList();
  }

  @Test
  void unknownPriceIsNotZeroNorPassesBudget() {
    Offer unknown = clone(offers.get(0));
    unknown.price.amountCents = null;
    var fp = Ranking.finalPrice(unknown.price);
    assertNull(fp.cents);
    assertFalse(fp.known);
    var candidate = rank(List.of(unknown), true).ranked.get(0);
    assertEquals("unverified", candidate.status);
    assertEquals(0.0, candidate.breakdown.cost);
    assertTrue(candidate.constraints.stream()
        .filter(c -> c.constraint.attribute.equals("total"))
        .anyMatch(c -> c.outcome.equals("unknown")));
  }

  @Test
  void doesNotCompareDifferentCurrenciesOrUnits() {
    Offer currency = clone(offers.get(0));
    currency.price.currency = "CHF";
    assertTrue(rank(List.of(currency), true).excluded.get(0).reasons.get(0).contains("Different currency"));
    Offer units = clone(offers.get(0));
    var ram = (AttrValue.NumberVal) units.attributes.get("ramGb").valueOrNull();
    ram.unit = "MB";
    assertEquals("unverified", rank(List.of(units), true).ranked.get(0).status);
  }

  @Test
  void appliesBothPriceBounds() {
    ShoppingConfig config = JsonUtils.deepCopy(context.config);
    config.budgetMin = 400.0;
    config.budgetMax = 700.0;
    config.budgetHard = true;
    var constraints = Shopping.constraintsFor(config);
    assertTrue(constraints.stream().anyMatch(c -> c.attribute.equals("total") && c.op.equals(">=")
        && ((Number) c.value).doubleValue() == 40000 && c.hard));
    List<Offer> items = new ArrayList<>();
    int[] cents = {39999, 40000, 70000, 70001};
    for (int i = 0; i < cents.length; i++) {
      Offer o = clone(offers.get(0));
      o.id = "range-" + i;
      o.price.amountCents = (long) cents[i];
      items.add(o);
    }
    var spec = new Shopping.CategorySpec("laptop", List.of());
    var hard = Ranking.rankOffers(items, constraints, spec, "EUR", null);
    assertEquals(Set.of("range-1", "range-2"), new HashSet<>(ids(hard)));
    assertEquals(2, hard.excluded.size());
    ShoppingConfig softConfig = JsonUtils.deepCopy(config);
    softConfig.budgetHard = false;
    assertEquals(4, Ranking.rankOffers(items, Shopping.constraintsFor(softConfig), spec, "EUR", null).ranked.size());
  }

  @Test
  void normalizesMajorUnitPriceFloor() {
    ShoppingConfig config = JsonUtils.deepCopy(context.config);
    config.requirements = List.of(new Requirement("Price above 10k CHF", true, "price", ">=", 10000, "CHF"));
    var constraints = Shopping.constraintsFor(config);
    assertTrue(constraints.stream().anyMatch(c -> c.attribute.equals("total")
        && ((Number) c.value).doubleValue() == 1000000));
    var result = Ranking.rankOffers(List.of(offers.get(0)), constraints,
        new Shopping.CategorySpec("laptop", List.of()), "EUR", null);
    assertTrue(String.join(" ", result.excluded.get(0).reasons).contains("Final listed price"));
  }

  @Test
  void matchesSellerEnumSynonymsAndBrandExclusion() {
    Offer watch = clone(offers.get(0));
    watch.attributes.put("caseMaterial", Field.sellerClaim(new AttrValue.TextVal("Stainless steel"), watch.evidence));
    watch.attributes.put("origin", Field.sellerClaim(new AttrValue.TextVal("Made in Switzerland"), watch.evidence));
    watch.attributes.put("complication", Field.sellerClaim(new AttrValue.TextVal("moon-phase indicator"), watch.evidence));
    ShoppingConfig config = JsonUtils.deepCopy(context.config);
    config.requirements = List.of(
        new Requirement("Steel case", true, "caseMaterial", "=", "steel", null),
        new Requirement("Swiss made", true, "origin", "=", "Swiss made", null),
        new Requirement("Moonphase", true, "complication", "=", "moonphase", null));
    var result = Ranking.rankOffers(List.of(watch), Shopping.constraintsFor(config),
        new Shopping.CategorySpec("watch", List.of()), "EUR", null);
    assertEquals(1, result.ranked.size());
    assertTrue(result.ranked.get(0).constraints.stream().allMatch(c -> c.outcome.equals("pass")));

    ShoppingConfig brandCfg = JsonUtils.deepCopy(context.config);
    brandCfg.requirements = List.of(new Requirement("Avoid Rolex", true, "brandExcluded", "=", "not Rolex", null));
    Offer excluded = clone(offers.get(0));
    excluded.title = "Rolex Submariner";
    excluded.seller = "Rolex";
    Offer allowed = clone(offers.get(0));
    allowed.title = "IWC Portofino";
    var spec = new Shopping.CategorySpec("laptop", List.of());
    var exResult = Ranking.rankOffers(List.of(excluded), Shopping.constraintsFor(brandCfg), spec, "EUR", null);
    assertTrue(String.join(" ", exResult.excluded.get(0).reasons).contains("Rolex is excluded"));
    assertEquals(1, Ranking.rankOffers(List.of(allowed), Shopping.constraintsFor(brandCfg), spec, "EUR", null).ranked.size());

    ShoppingConfig legacy = JsonUtils.deepCopy(context.config);
    legacy.requirements = List.of(new Requirement("Avoid Rolex", true, "brand", "=", "Exclude Rolex", null));
    var legacyResult = Ranking.rankOffers(List.of(excluded), Shopping.constraintsFor(legacy), spec, "EUR", null);
    assertTrue(String.join(" ", legacyResult.excluded.get(0).reasons).contains("Rolex is excluded"));
  }

  @Test
  void learnRefinementsApplyWithoutMutatingOriginal() {
    DiscoveryContext refined = JsonUtils.deepCopy(context);
    refined.config.requirements = new ArrayList<>(List.of(new Requirement("16 GB", true, "ramGb", ">=", 16, "GB")));
    com.fairbuy.core.Feedback feedback = new com.fairbuy.core.Feedback();
    feedback.id = "f1";
    feedback.reason = "Actually 8 GB and EUR 900 are okay";
    feedback.at = java.time.Instant.now().toString();
    feedback.learned = List.of(
        new Requirement("8 GB is enough", false, "ramGb", ">=", 8, "GB"),
        new Requirement("Budget EUR 900", true, "total", "<=", 90000, "cents"));
    refined.feedback = List.of(feedback);
    var effective = Shopping.effectiveConfig(refined);
    assertEquals(1, effective.requirements.size());
    assertEquals(8, ((Number) effective.requirements.get(0).value).intValue());
    assertEquals(900.0, effective.budgetMax);
    assertTrue(effective.budgetHard);
    assertEquals(16, ((Number) refined.config.requirements.get(0).value).intValue());
    assertEquals(700.0, refined.config.budgetMax);
  }

  // ---- score calibration ----

  private Offer offerAt(String id, Long cents) {
    Offer o = clone(offers.get(0));
    o.id = id;
    o.price.amountCents = cents;
    return o;
  }

  private ComparisonResult score(List<Offer> items, List<Constraint> constraints) {
    var spec = new Shopping.CategorySpec("laptop", List.of(new Shopping.CategorySpec.Attr("ramGb", "GB")));
    return Ranking.rankOffers(items, constraints, spec, "EUR", null);
  }

  private ComparisonResult.RankedOffer byId(ComparisonResult result, String id) {
    return result.ranked.stream().filter(r -> r.offerId.equals(id)).findFirst().orElseThrow();
  }

  @Test
  void smallPriceGapStaysSmall() {
    var result = score(List.of(offerAt("a", 50000L), offerAt("b", 51000L)), List.of());
    assertEquals(0.6, byId(result, "a").breakdown.cost, 1e-9);
    assertEquals(0.6 * 50000.0 / 51000.0, byId(result, "b").breakdown.cost, 1e-4);
  }

  @Test
  void checkablePreferenceScoresFullShare() {
    Constraint ram16 = new Constraint("ramGb", ">=", 16, false);
    var top = score(List.of(offerAt("a", 50000L)), List.of(ram16)).ranked.get(0);
    assertEquals(0.3, top.weights.cost);
    assertEquals(0.5, top.weights.suitability);
    assertEquals(0.2, top.weights.reliability);
    assertEquals(0.5, top.breakdown.suitability);
    assertEquals(0.3 + 0.5 + 0.2 * 0.9, top.score, 1e-4);
  }

  @Test
  void redistributesWhenNoCheckablePreference() {
    Constraint coding = new Constraint("uninterpreted_0", "=", "Good for coding", false);
    var none = score(List.of(offerAt("a", 50000L)), List.of());
    var unchecked = score(List.of(offerAt("a", 50000L)), List.of(coding));
    assertEquals(0.6, none.ranked.get(0).weights.cost);
    assertEquals(0.6 + 0.4 * 0.9, none.ranked.get(0).score, 1e-4);
    assertEquals(none.ranked.get(0).score, unchecked.ranked.get(0).score);
    assertEquals("unknown", unchecked.ranked.get(0).constraints.get(0).outcome);
    assertTrue(unchecked.warnings.contains("1 preference cannot be checked automatically and does not affect scores."));
  }

  @Test
  void scorePointsAddUp() {
    for (var ranked : rank(offers, false).ranked) {
      var points = Ranking.scorePoints(ranked);
      int sum = ((Number) points.get("cost")).intValue() + ((Number) points.get("suitability")).intValue()
          + ((Number) points.get("reliability")).intValue();
      assertEquals(((Number) points.get("total")).intValue(), sum);
      assertEquals(Math.round(ranked.score * 100), ((Number) points.get("total")).intValue());
    }
    var synthetic = new ComparisonResult.RankedOffer();
    synthetic.score = 0.6667;
    synthetic.breakdown = new ComparisonResult.Components(0.2222, 0.2222, 0.2223);
    var points = Ranking.scorePoints(synthetic);
    assertEquals(22, ((Number) points.get("cost")).intValue());
    assertEquals(22, ((Number) points.get("suitability")).intValue());
    assertEquals(23, ((Number) points.get("reliability")).intValue());
    assertEquals(67, ((Number) points.get("total")).intValue());
  }

  // ---- shopping country ----

  private Offer liveOffer(String id, String url, SellerMarket market) {
    Offer o = clone(offers.get(0));
    o.id = id;
    o.mode = "live";
    o.provenanceUrl = url;
    o.sellerMarket = market;
    return o;
  }

  private List<Product> productsOf(List<Offer> items) {
    List<Product> out = new ArrayList<>();
    for (Offer o : items) {
      Product p = new Product();
      p.id = o.id;
      p.name = o.id;
      p.offers = List.of(o);
      out.add(p);
    }
    return out;
  }

  private DiscoveryContext chileContext() {
    DiscoveryContext chile = JsonUtils.deepCopy(context);
    chile.config.country = "CL";
    chile.config.city = "Santiago";
    chile.config.currency = "EUR";
    return chile;
  }

  @Test
  void excludesSellerKnownToSellElsewhere() {
    var result = Shopping.rankProducts(productsOf(List.of(
        liveOffer("galaxus", "https://www.galaxus.de/p/1", new SellerMarket(List.of("DE"), "domain")),
        liveOffer("amazon", "https://www.amazon.de/dp/1", new SellerMarket(List.of("DE", "AT"), "source_catalog")))),
        chileContext());
    assertTrue(result.ranked.isEmpty());
    var galaxus = result.excluded.stream().filter(e -> e.offerId.equals("galaxus")).findFirst().orElseThrow();
    assertTrue(galaxus.reasons.contains("Seller serves DE, not CL (from its .de domain)"));
    var amazon = result.excluded.stream().filter(e -> e.offerId.equals("amazon")).findFirst().orElseThrow();
    assertTrue(amazon.reasons.contains("Seller serves DE, AT, not CL (per the source catalog)"));
  }

  @Test
  void keepsLocalGlobalAndUnidentifiedMarkets() {
    var result = Shopping.rankProducts(productsOf(List.of(
        liveOffer("local", "https://www.falabella.com/p/1", new SellerMarket(List.of("CL"), "source_catalog")),
        liveOffer("global", "https://www.etsy.com/listing/1", new SellerMarket("global", "source_catalog")),
        liveOffer("unknown", "https://www.ldlc.com/p/1", null))), chileContext());
    assertEquals(3, result.ranked.size());
    var local = byId(result, "local");
    var last = local.constraints.get(local.constraints.size() - 1);
    assertEquals("pass", last.outcome);
    assertEquals("Seller serves CL (per the source catalog)", last.reason);
    assertEquals("pass", byId(result, "global").constraints.get(byId(result, "global").constraints.size() - 1).outcome);
    var unknown = byId(result, "unknown");
    assertEquals("unknown", unknown.constraints.get(unknown.constraints.size() - 1).outcome);
    assertEquals("Delivery to CL is not verified",
        unknown.constraints.get(unknown.constraints.size() - 1).reason);
    assertEquals("unverified", unknown.status);
  }

  @Test
  void flagsForeignCurrencyAndSkipsFixtures() {
    var chile = chileContext();
    assertEquals("Prices must be in EUR, but sellers in CL usually list in CLP. Switch the currency to CLP to compare local offers.",
        Shopping.rankProducts(List.of(), chile).warnings.get(0));
    assertFalse(String.join(" ", Shopping.rankProducts(List.of(), context).warnings).contains("Switch the currency"));
    var fixtureResult = Shopping.rankProducts(productsOf(List.of(offers.get(0))), chile);
    assertTrue(fixtureResult.ranked.get(0).constraints.stream()
        .noneMatch(c -> c.constraint.attribute.equals("sellerMarket")));
  }

  @Test
  void roundOutcomeSeparatesCases() {
    com.fairbuy.core.DiscoveryRound round = new com.fairbuy.core.DiscoveryRound();
    assertEquals("nothing_retrieved", Shopping.roundOutcome(round));
    round.sources = List.of(new SourceInfo("https://shop.example.org/p", "p"));
    round.ranking = new ComparisonResult();
    assertEquals("nothing_grounded", Shopping.roundOutcome(round));
    Product product = new Product();
    round.products = List.of(product);
    assertEquals("all_excluded", Shopping.roundOutcome(round));
    round.ranking.ranked = List.of(new ComparisonResult.RankedOffer());
    assertEquals("found", Shopping.roundOutcome(round));
  }

  @Test
  void readableCheckLabels() {
    DiscoveryContext ereader = JsonUtils.deepCopy(context);
    ereader.config.category = "e-reader";
    ereader.config.country = null;
    ereader.config.requirements = List.of(
        new Requirement("Warm light", false, null, null, null, null),
        new Requirement("Kobo", false, "brand", "=", "Kobo", null),
        new Requirement("At least 32 GB storage", false, "storageGb", ">=", 32, "GB"));
    Offer offer = clone(offers.get(0));
    offer.title = "Kobo Clara Colour";
    offer.attributes = new java.util.LinkedHashMap<>();
    var reasons = Shopping.rankProducts(productsOf(List.of(offer)).stream()
            .peek(p -> { p.id = "k"; p.name = "Kobo Clara Colour"; }).toList(), ereader)
        .ranked.get(0).constraints.stream().map(c -> c.reason).toList();
    // first constraint is the (soft) budget? context budgetMax=700 hard=false? budgetHard default false in clone? reasons[0] may vary; TS slices from warm light.
    assertTrue(reasons.contains("Warm light: cannot be checked automatically"));
    assertTrue(reasons.contains("Kobo: in the product name"));
    assertTrue(reasons.contains("At least 32 GB storage: not stated by the seller"));
    var fallback = Ranking.rankOffers(List.of(offer),
        List.of(new Constraint("batteryHours", ">=", 12, false)),
        new Shopping.CategorySpec("x", List.of()), "EUR", null);
    assertEquals("Battery hours: not stated by the seller", fallback.ranked.get(0).constraints.get(0).reason);
  }

  @Test
  void configValidationPort() {
    // budgetMin > budgetMax rejected through Validators (see ValidatorsTest for the full matrix).
    assertEquals(List.of("intended use", "country"),
        Shopping.missingForSearch(withCategory(ShoppingConfig.empty(), "laptop")));
  }

  private static ShoppingConfig withCategory(ShoppingConfig c, String category) {
    ShoppingConfig copy = JsonUtils.deepCopy(c);
    copy.category = category;
    return copy;
  }
}
