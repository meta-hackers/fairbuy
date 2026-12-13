package com.fairbuy.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Shopping {
  private Shopping() {}

  public static final int DISCOVERY_MIN_PRODUCTS = 4;
  public static final int ASK_QUESTION_CAP = 3;
  public static final int MAX_DROPPED = 50;
  public static final int MAX_DISCOVERY_ACTIVITIES = 50;
  public static final int MAX_MISSING_QUESTIONS = 20;
  public static final String TOTAL_ATTRIBUTE = "total";
  public static final String UNINTERPRETED_PREFIX = "uninterpreted_";
  private static final Set<String> PRICE_ATTRIBUTES = Set.of("price", "budget", "budgetmax");

  public static final Map<String, String> DROP_REASONS = Map.of(
      "url_not_in_sources", "Its link was not among the pages this search returned",
      "quote_not_grounded", "Its quoted evidence was not found on the returned pages",
      "not_a_seller", "The page is a specification, review or comparison site, not a seller",
      "previously_discarded", "You removed this product earlier",
      "duplicate", "Same model listed twice; its offers were merged");

  public static List<Constraint> constraintsFor(ShoppingConfig config) {
    List<Constraint> out = new ArrayList<>();
    // budgetMin/budgetMax unshift order in TS: budgetMax first, then budgetMin unshifted before it.
    if (config.budgetMax != null) {
      out.add(new Constraint(TOTAL_ATTRIBUTE, "<=", (double) Math.round(config.budgetMax * 100), config.budgetHard));
    }
    if (config.budgetMin != null) {
      out.add(0, new Constraint(TOTAL_ATTRIBUTE, ">=", (double) Math.round(config.budgetMin * 100), config.budgetHard));
    }
    for (int i = 0; i < config.requirements.size(); i++) {
      Requirement r = config.requirements.get(i);
      String attribute = r.attribute != null ? r.attribute : UNINTERPRETED_PREFIX + i;
      if (PRICE_ATTRIBUTES.contains(attribute.toLowerCase()) && r.value instanceof Number n) {
        out.add(new Constraint(TOTAL_ATTRIBUTE, r.op != null ? r.op : "=", (double) Math.round(n.doubleValue() * 100), r.hard));
      } else {
        Object v = r.value != null ? r.value : r.label;
        out.add(new Constraint(attribute, r.op != null ? r.op : "=", v, r.hard, r.label));
      }
    }
    return out;
  }

  public static ShoppingConfig effectiveConfig(DiscoveryContext context) {
    ShoppingConfig config = JsonUtils.deepCopy(context.config);
    if (config.requirements == null) config.requirements = new ArrayList<>();
    for (Feedback f : context.feedback) {
      for (Requirement learned : f.learned) {
        if (TOTAL_ATTRIBUTE.equals(learned.attribute) && learned.value instanceof Number n
            && "<=".equals(learned.op) && n.doubleValue() > 0) {
          config.budgetMax = n.doubleValue() / 100;
          config.budgetHard = learned.hard;
        } else {
          if (learned.attribute != null) {
            String attr = learned.attribute;
            config.requirements.removeIf(r -> attr.equals(r.attribute));
          }
          config.requirements.add(JsonUtils.deepCopy(learned));
        }
      }
    }
    return config;
  }

  public static boolean isConfigReady(ShoppingConfig config) {
    return config.category != null && !config.category.isBlank()
        && config.purpose != null && !config.purpose.isBlank()
        && config.country != null;
  }

  public static List<String> missingForSearch(ShoppingConfig config) {
    List<String> out = new ArrayList<>();
    if (config.category == null || config.category.isBlank()) out.add("product category");
    if (config.purpose == null || config.purpose.isBlank()) out.add("intended use");
    if (config.country == null) out.add("country");
    return out;
  }

  public static int askRounds(ShoppingSession session) {
    int n = 0;
    for (ChatMessage m : session.askMessages) if ("assistant".equals(m.role)) n++;
    return n;
  }

  public record CategorySpec(String id, List<Attr> attributes) {
    public record Attr(String key, String unit) {}
  }

  public static ComparisonResult rankProducts(List<Product> products, DiscoveryContext context) {
    ShoppingConfig config = effectiveConfig(context);
    List<Offer> offers = new ArrayList<>();
    for (Product p : products) offers.addAll(p.offers);
    List<CategorySpec.Attr> attrs = new ArrayList<>();
    for (Requirement r : config.requirements) {
      if (r.attribute != null) attrs.add(new CategorySpec.Attr(r.attribute, r.unit));
    }
    CategorySpec spec = new CategorySpec(config.category != null ? config.category : "products", attrs);
    ComparisonResult result = Ranking.rankOffers(offers, constraintsFor(config), spec,
        config.currency, config.country);
    String local = config.country != null ? CountryCurrencies.currencyForCountry(config.country) : null;
    if (local != null && !local.equals(config.currency)) {
      result.warnings.add(0, "Prices must be in " + config.currency + ", but sellers in " + config.country
          + " usually list in " + local + ". Switch the currency to " + local + " to compare local offers.");
    }
    return result;
  }

  public static String roundOutcome(DiscoveryRound round) {
    if (round.ranking != null && !round.ranking.ranked.isEmpty()) return "found";
    if (!round.products.isEmpty()) return "all_excluded";
    return !round.sources.isEmpty() ? "nothing_grounded" : "nothing_retrieved";
  }

  /** Stored snapshots may carry an outdated ranking; always recompute for responses. */
  public static ShoppingSession withCurrentRankings(ShoppingSession session) {
    for (DiscoveryRound round : session.rounds) {
      if (round.ranking != null) round.ranking = rankProducts(round.products, round.context);
    }
    return session;
  }

  public static List<Product> allProducts(ShoppingSession session) {
    Map<String, Product> byId = new LinkedHashMap<>();
    for (DiscoveryRound r : session.rounds) for (Product p : r.products) byId.putIfAbsent(p.id, p);
    return new ArrayList<>(byId.values());
  }

  public static DiscoveryRound latestRound(ShoppingSession session) {
    return session.rounds.isEmpty() ? null : session.rounds.get(session.rounds.size() - 1);
  }

  public static List<Product> activeProducts(ShoppingSession session) {
    var discarded = new java.util.HashSet<String>();
    for (Feedback f : session.feedback) if (f.productId != null) discarded.add(f.productId);
    DiscoveryRound latest = latestRound(session);
    List<Product> out = new ArrayList<>();
    if (latest != null) for (Product p : latest.products) if (!discarded.contains(p.id)) out.add(p);
    return out;
  }

  public static SellerSearch sellerSearchFor(ShoppingSession session, String productId) {
    SellerSearch s = session.sellerSearch;
    return (s != null && productId != null && productId.equals(s.productId)) ? s : null;
  }

  public static String formatQuestionAnswer(List<AskQuestion.Option> options, List<String> selectedIds, String freeText) {
    var selected = new java.util.HashSet<>(selectedIds);
    List<String> labels = new ArrayList<>();
    for (AskQuestion.Option o : options) if (selected.contains(o.id)) labels.add(o.label);
    String other = freeText == null ? "" : freeText.trim();
    List<String> parts = new ArrayList<>();
    if (!labels.isEmpty()) parts.add(String.join(", ", labels));
    if (!other.isEmpty()) parts.add(other);
    return String.join(" \u2014 ", parts);
  }
}
