package com.fairbuy.core;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Deterministic ranking engine 3.1.0 — port of packages/core/src/ranking.ts. No model-generated scores. */
public final class Ranking {
  private Ranking() {}

  public static final String RANKING_VERSION = "3.1.0";

  public static ComparisonResult.RankedPrice finalPrice(FinalPrice price) {
    return new ComparisonResult.RankedPrice(price.amountCents, price.amountCents != null);
  }

  static String normalizeEnum(String value) {
    String n = Normalizer.normalize(value, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
    return n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim().replaceAll("\\s+", " ");
  }

  private static final String[][] ENUM_SYNONYMS = {
      {"swiss", "switzerland", "swiss made", "made in switzerland"},
      {"steel", "stainless steel"},
      {"moonphase", "moon phase"},
      {"manual", "hand wound", "manually wound", "manual winding"},
      {"automatic", "self winding"},
  };

  static boolean enumMatches(String actual, String expected) {
    String a = normalizeEnum(actual);
    String e = normalizeEnum(expected);
    if (a.isEmpty() || e.isEmpty()) return false;
    if (a.equals(e)) return true;
    if ((" " + a + " ").contains(e + " ") || (" " + e + " ").contains(a + " ")) {
      // TS checks `${a} `.includes(`${e} `) — prefix-word containment, NOT full containment
      // with a leading space requirement. Replicate precisely:
      if ((a + " ").contains(e + " ") || (e + " ").contains(a + " ")) return true;
    }
    if ((a + " ").contains(e + " ") || (e + " ").contains(a + " ")) return true;
    for (String[] group : ENUM_SYNONYMS) {
      boolean aIn = false, eIn = false;
      for (String v : group) {
        if ((a + " ").contains(v + " ")) aIn = true;
        if ((e + " ").contains(v + " ")) eIn = true;
      }
      if (aIn && eIn) return true;
    }
    return false;
  }

  static boolean isBrandExclusion(Constraint c) {
    String attribute = c.attribute.toLowerCase(Locale.ROOT);
    String value = String.valueOf(c.value).trim().toLowerCase(Locale.ROOT);
    return attribute.equals("brandexcluded") || attribute.equals("brandexclude")
        || (attribute.equals("brand") && Pattern.compile("^(?:not|no|exclude|avoid)\\b").matcher(value).find());
  }

  public static ComparisonResult.ConstraintResult evaluateMarket(Offer offer, String country) {
    Constraint constraint = new Constraint("sellerMarket", "=", country, true);
    SellerMarket market = offer.sellerMarket;
    if (market == null) {
      return new ComparisonResult.ConstraintResult(constraint, "unknown", "Delivery to " + country + " is not verified");
    }
    String basis = "source_catalog".equals(market.basis) ? "per the source catalog"
        : "from its ." + lastLabel(Sources.hostOf(offer.provenanceUrl)) + " domain";
    if (market.serves(country)) {
      return new ComparisonResult.ConstraintResult(constraint, "pass", "Seller serves " + country + " (" + basis + ")");
    }
    return new ComparisonResult.ConstraintResult(constraint, "fail",
        "Seller serves " + String.join(", ", market.countryList()) + ", not " + country + " (" + basis + ")");
  }

  private static String lastLabel(String host) {
    if (host == null) return "";
    String[] parts = host.split("\\.");
    return parts.length == 0 ? "" : parts[parts.length - 1];
  }

  static String checkName(Constraint c) {
    if (c.label != null && !c.label.isBlank()) return c.label.trim();
    String words = c.attribute.replaceAll("([a-z])([A-Z])", "$1 $2").replaceAll("[_-]+", " ").toLowerCase(Locale.ROOT);
    return words.isEmpty() ? words : Character.toUpperCase(words.charAt(0)) + words.substring(1);
  }

  private static boolean compare(double actual, double expected, String op) {
    return switch (op) {
      case ">=" -> actual >= expected;
      case "<=" -> actual <= expected;
      default -> actual == expected;
    };
  }

  private static Object attrStringValue(AttrValue attr) {
    // TS: typeof field.value === 'string' ? enum-wrap : field.value. Our condition fields are strings.
    return attr.stringValue();
  }

  public static ComparisonResult.ConstraintResult evaluateConstraint(Offer offer, Constraint c, Shopping.CategorySpec spec) {
    java.util.function.BiFunction<String, String, ComparisonResult.ConstraintResult> result =
        (outcome, reason) -> new ComparisonResult.ConstraintResult(c, outcome, reason);
    String name = checkName(c);
    if (c.attribute.startsWith(Shopping.UNINTERPRETED_PREFIX)) {
      String label = (c.label != null && !c.label.isBlank()) ? c.label.trim() : String.valueOf(c.value);
      return result.apply("unknown", label + ": cannot be checked automatically");
    }
    if (Shopping.TOTAL_ATTRIBUTE.equals(c.attribute)) {
      if (!(c.value instanceof Number) || "in".equals(c.op)) return result.apply("unknown", "Unsupported budget comparison");
      double expected = ((Number) c.value).doubleValue();
      var price = finalPrice(offer.price);
      if (!price.known) return result.apply("unknown", "Final listed price is not stated");
      boolean ok = compare(price.cents, expected, c.op);
      return result.apply(ok ? "pass" : "fail",
          "Final listed price " + (ok ? "meets" : "does not meet") + " your budget");
    }
    if (isBrandExclusion(c)) {
      String brandText = String.valueOf(c.value).replaceFirst("(?i)^(not|no|exclude|avoid)\\b", "").trim().split("\\s[-\\u2013\\u2014]\\s")[0];
      String brand = normalizeEnum(brandText);
      if (brand.isEmpty()) return result.apply("unknown", "The excluded brand is not specified");
      Field<AttrValue> brandField = offer.attributes.get("brand");
      String statedBrand = "";
      if (brandField != null && !brandField.isUnknown() && brandField.valueOrNull() instanceof AttrValue.TextVal tv) {
        statedBrand = tv.value;
      }
      String haystack = normalizeEnum(offer.title + " " + offer.seller + " " + offer.provenanceUrl + " " + statedBrand);
      String display = Character.toUpperCase(brand.charAt(0)) + brand.substring(1);
      return (haystack + " ").contains(brand + " ")
          ? result.apply("fail", display + " is excluded by your requirements")
          : result.apply("pass", display + " was not found in the offer metadata");
    }
    Field<?> field = "condition".equals(c.attribute) ? offer.condition : offer.attributes.get(c.attribute);
    if (c.attribute.equalsIgnoreCase("brand") && (field == null || field.isUnknown())) {
      List<String> wanted = new ArrayList<>();
      if (c.value instanceof List<?> list) for (Object v : list) wanted.add(normalizeEnum(String.valueOf(v)));
      else wanted.add(normalizeEnum(String.valueOf(c.value)));
      wanted.removeIf(String::isEmpty);
      String title = normalizeEnum(offer.title);
      for (String brand : wanted) {
        if ((" " + title + " ").contains(" " + brand + " ")) {
          return result.apply("pass", name + ": in the product name");
        }
      }
    }
    if (field == null || field.isUnknown()) return result.apply("unknown", name + ": not stated by the seller");
    Object rawValue = field.valueOrNull();
    AttrValue attr;
    if (rawValue instanceof String s) {
      attr = new AttrValue.EnumVal(s);
    } else if (rawValue instanceof AttrValue av) {
      attr = av;
    } else {
      return result.apply("unknown", name + ": cannot be compared reliably");
    }
    if (attr instanceof AttrValue.NumberVal num && c.value instanceof Number && !"in".equals(c.op)) {
      String unit = null;
      for (var a : spec.attributes()) if (a.key().equals(c.attribute)) unit = a.unit();
      if (unit != null && num.unit != null && !num.unit.equals(unit)) {
        return result.apply("unknown", name + ": stated in " + num.unit + ", not " + unit);
      }
      double expected = ((Number) c.value).doubleValue();
      boolean ok = compare(num.value, expected, c.op);
      String wantedWord = ">=".equals(c.op) ? "at least" : "<=".equals(c.op) ? "at most" : "exactly";
      return result.apply(ok ? "pass" : "fail",
          name + ": " + formatNumber(num.value) + " " + num.unit + " (wanted " + wantedWord + " " + formatNumber(expected) + " " + num.unit + ")");
    }
    if ("in".equals(c.op) && c.value instanceof List<?> list && attr.stringValue() != null) {
      boolean matches = false;
      for (Object v : list) if (v instanceof String s && enumMatches(attr.stringValue(), s)) matches = true;
      return result.apply(matches ? "pass" : "fail", name + ": " + attr.stringValue());
    }
    if ("=".equals(c.op) && ((attr.stringValue() != null && c.value instanceof String)
        || (!(c.value instanceof String) && typeMatches(attr, c.value)))) {
      boolean matches;
      if (attr.stringValue() != null && c.value instanceof String cs) matches = enumMatches(attr.stringValue(), cs);
      else matches = attrEquals(attr, c.value);
      return result.apply(matches ? "pass" : "fail", name + ": " + displayValue(attr));
    }
    return result.apply("unknown", name + ": cannot be compared reliably");
  }

  private static boolean typeMatches(AttrValue attr, Object constraintValue) {
    if (attr instanceof AttrValue.BoolVal) return constraintValue instanceof Boolean;
    if (attr instanceof AttrValue.NumberVal) return constraintValue instanceof Number;
    return constraintValue instanceof String;
  }

  private static boolean attrEquals(AttrValue attr, Object v) {
    if (attr instanceof AttrValue.BoolVal b) return v instanceof Boolean bv && b.value == bv;
    if (attr instanceof AttrValue.NumberVal n) return v instanceof Number nv && n.value == nv.doubleValue();
    return v != null && String.valueOf(v).equals(attr.stringValue());
  }

  private static String displayValue(AttrValue attr) {
    if (attr instanceof AttrValue.NumberVal n) return formatNumber(n.value) + " " + n.unit;
    if (attr instanceof AttrValue.BoolVal b) return String.valueOf(b.value);
    return attr.stringValue();
  }

  static String formatNumber(double d) {
    if (d == Math.rint(d) && Double.isFinite(d) && Math.abs(d) < 1e15) return Long.toString((long) d);
    return Double.toString(d);
  }

  private record Candidate(Offer offer, List<ComparisonResult.ConstraintResult> results,
                           ComparisonResult.RankedPrice price) {}

  public static ComparisonResult rankOffers(List<Offer> offers, List<Constraint> constraints,
      Shopping.CategorySpec spec, String currency, String country) {
    ComparisonResult out = new ComparisonResult();
    out.rankingVersion = RANKING_VERSION;
    List<Candidate> candidates = new ArrayList<>();
    for (Offer offer : offers) {
      List<ComparisonResult.ConstraintResult> results = new ArrayList<>();
      for (Constraint c : constraints) results.add(evaluateConstraint(offer, c, spec));
      if (country != null && "live".equals(offer.mode)) results.add(evaluateMarket(offer, country));
      List<String> reasons = new ArrayList<>();
      for (var r : results) if (r.constraint.hard && "fail".equals(r.outcome)) reasons.add(r.reason);
      if ("sold_out".equals(offer.availability)) reasons.add("Sold out");
      if (!offer.price.currency.equals(currency)) {
        reasons.add("Different currency (" + offer.price.currency + "); no exchange rate assumed");
      }
      if (!reasons.isEmpty()) {
        out.excluded.add(new ComparisonResult.Excluded(offer.id, reasons));
      } else {
        candidates.add(new Candidate(offer, results, finalPrice(offer.price)));
      }
    }
    long cheapest = Long.MAX_VALUE;
    for (Candidate c : candidates) if (c.price.known) cheapest = Math.min(cheapest, c.price.cents);

    List<Constraint> checkable = new ArrayList<>();
    long uncheckedPreferences = 0;
    for (Constraint c : constraints) {
      if (c.attribute.startsWith(Shopping.UNINTERPRETED_PREFIX)) {
        if (!c.hard) uncheckedPreferences++;
      } else checkable.add(c);
    }
    boolean hasSoft = checkable.stream().anyMatch(c -> !c.hard);
    double wCost = hasSoft ? 0.3 : 0.6;
    double wSuit = hasSoft ? 0.5 : 0.0;
    double wRel = hasSoft ? 0.2 : 0.4;

    List<String> evidenceAttributes = new ArrayList<>();
    for (Constraint c : checkable) {
      if (!Shopping.TOTAL_ATTRIBUTE.equals(c.attribute) && !"condition".equals(c.attribute) && !isBrandExclusion(c)) {
        if (!evidenceAttributes.contains(c.attribute)) evidenceAttributes.add(c.attribute);
      }
    }
    Map<String, Double> evidenceWeights = Map.of("verified", 1.0, "seller_claim", 0.9, "estimate", 0.5, "unknown", 0.0);

    List<ComparisonResult.RankedOffer> ranked = new ArrayList<>();
    for (Candidate cand : candidates) {
      double cost = !cand.price().known ? 0 : cand.price().cents == 0 ? 1 : (double) cheapest / cand.price().cents;
      List<ComparisonResult.ConstraintResult> soft = new ArrayList<>();
      for (var r : cand.results()) {
        if (!r.constraint.hard && !r.constraint.attribute.startsWith(Shopping.UNINTERPRETED_PREFIX)) soft.add(r);
      }
      double suitability = soft.isEmpty() ? 0
          : (double) soft.stream().filter(r -> "pass".equals(r.outcome)).count() / soft.size();
      List<String> values = new ArrayList<>();
      values.add(cand.offer().condition != null ? cand.offer().condition.status() : "unknown");
      values.add(cand.price().known ? "seller_claim" : "unknown");
      for (String key : evidenceAttributes) {
        Field<AttrValue> f = cand.offer().attributes.get(key);
        values.add(f != null ? f.status() : "unknown");
      }
      double reliability = values.stream().mapToDouble(s -> evidenceWeights.getOrDefault(s, 0.0)).sum() / values.size();
      var breakdown = new ComparisonResult.Components(round4(cost * wCost), round4(suitability * wSuit), round4(reliability * wRel));
      var weights = new ComparisonResult.Components(wCost, wSuit, wRel);
      boolean unverified = !cand.price().known || !"available".equals(cand.offer().availability)
          || cand.results().stream().anyMatch(r -> r.constraint.hard && "unknown".equals(r.outcome));
      var ro = new ComparisonResult.RankedOffer();
      ro.offerId = cand.offer().id;
      ro.status = unverified ? "unverified" : "feasible";
      ro.score = round4(breakdown.cost + breakdown.suitability + breakdown.reliability);
      ro.price = cand.price();
      ro.constraints = cand.results();
      ro.breakdown = breakdown;
      ro.weights = weights;
      ranked.add(ro);
    }
    ranked.sort(Comparator.comparingDouble((ComparisonResult.RankedOffer r) -> -r.score).thenComparing(r -> r.offerId));
    for (int i = 0; i < ranked.size(); i++) ranked.get(i).rank = i + 1;
    out.ranked = ranked;

    List<String> warnings = new ArrayList<>();
    if (offers.stream().anyMatch(o -> "fixture".equals(o.mode))) warnings.add("Synthetic examples \u2014 not current offers.");
    if (ranked.stream().anyMatch(r -> !r.price.known)) {
      warnings.add("Some final listed prices are not stated. Unknown prices earn no cost credit.");
    }
    if (uncheckedPreferences > 0) {
      warnings.add(uncheckedPreferences == 1 ? "1 preference cannot be checked automatically and does not affect scores."
          : uncheckedPreferences + " preferences cannot be checked automatically and do not affect scores.");
    }
    boolean close = false;
    for (int i = 0; i + 1 < ranked.size(); i++) {
      if (Math.abs(ranked.get(i).score - ranked.get(i + 1).score) < 0.02) close = true;
    }
    if (close) warnings.add("Close scores represent trade-offs, not a decisive winner.");
    out.warnings = warnings;
    return out;
  }

  private static double round4(double n) { return Math.round(n * 10000.0) / 10000.0; }

  /** Whole-number score parts that always add up to the displayed score (TS scorePoints). */
  public static Map<String, Number> scorePoints(ComparisonResult.RankedOffer ranked) {
    String[] keys = {"cost", "suitability", "reliability"};
    int total = (int) Math.round(ranked.score * 100);
    Map<String, Integer> points = new LinkedHashMap<>(Map.of("cost", 0, "suitability", 0, "reliability", 0));
    Map<String, Double> breakdown = Map.of(
        "cost", ranked.breakdown.cost, "suitability", ranked.breakdown.suitability, "reliability", ranked.breakdown.reliability);
    for (String k : keys) points.put(k, (int) Math.floor(breakdown.get(k) * 100));
    int rest = total - points.values().stream().mapToInt(i -> i).sum();
    List<String> sorted = new ArrayList<>(List.of(keys));
    sorted.sort((a, b) -> Double.compare((breakdown.get(b) * 100) % 1, (breakdown.get(a) * 100) % 1));
    for (String k : sorted) {
      if (rest <= 0) break;
      points.put(k, points.get(k) + 1);
      rest--;
    }
    points.put("total", total);
    return Map.copyOf(points);
  }
}
