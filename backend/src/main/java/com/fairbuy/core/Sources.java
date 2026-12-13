package com.fairbuy.core;

import java.net.URI;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Source catalog hints — port of packages/core/src/sources.ts. Hints are guidance, never evidence. */
public final class Sources {
  private Sources() {}

  public static final List<String> VERTICALS = List.of(
      "computers", "electronics", "food_delivery", "fashion", "watches", "home", "sports", "books", "auto", "general");
  public static final List<String> ROLES = List.of("seller", "marketplace", "spec", "review", "comparison");

  private static final int MAX_SELLERS = 8;
  private static final int MAX_SPECS = 3;
  private static final int MAX_REFERENCES = 4;

  public record SourceHint(String domain, String name, String role, String note) {}

  public record SourcePlan(String vertical, List<SourceHint> sellers, List<SourceHint> specs,
                           List<SourceHint> references, List<String> nonSellerDomains) {}

  private static final List<String> VERTICAL_ORDER = List.of(
      "computers", "electronics", "food_delivery", "fashion", "watches", "home", "sports", "books", "auto");

  private static final Map<String, List<String>> VERTICAL_KEYWORDS = Map.ofEntries(
      Map.entry("computers", List.of(
          "laptop", "notebook", "computer", "pc", "desktop", "workstation", "macbook", "thinkpad", "chromebook",
          "monitor", "gpu", "cpu", "ram", "ssd", "keyboard", "mouse", "gaming pc", "ordinateur", "portatile",
          "rechner", "pc fisso", "computer portatile")),
      Map.entry("electronics", List.of(
          "phone", "smartphone", "iphone", "galaxy", "pixel", "tv", "television", "televisore", "camera",
          "fotocamera", "mirrorless", "dslr", "headphone", "cuffie", "earbuds", "speaker", "diffusore",
          "console", "playstation", "xbox", "nintendo", "tablet", "ipad", "smartwatch", "smart watch", "apple watch",
          "washing machine", "lavatrice", "fridge", "frigorifero", "dishwasher", "lavastoviglie", "fernseher",
          "handy", "kopfhorer", "staubsauger", "aspirapolvere", "elettrodomestico", "elettronica", "electronics",
          "food processor", "robot da cucina", "kuchenmaschine",
          "battery", "batteries", "batteria", "batterie", "bateria", "baterias", "akku", "charger", "caricatore", "cargador",
          "gopro", "action cam", "action camera", "drone", "power bank", "powerbank", "memory card", "microsd")),
      Map.entry("food_delivery", List.of(
          "food delivery", "food order", "food", "restaurant", "ristorante", "pizza", "pizzeria", "sushi",
          "burger", "hamburger", "takeaway", "take-away", "takeout", "menu", "groceries", "grocery",
          "supermarket", "supermercato", "spesa", "cibo", "mangiare", "consegna", "essen", "lieferung",
          "nahrung", "nourriture", "livraison", "repas", "courses", "asporto", "domicilio")),
      Map.entry("fashion", List.of(
          "clothing", "clothes", "shoes", "sneakers", "jacket", "dress", "jeans", "shirt", "t-shirt",
          "fashion", "bag", "handbag", "sunglasses", "vestiti", "abbigliamento", "scarpe",
          "giacca", "vestito", "borsa", "occhiali da sole", "kleidung", "schuhe", "jacke", "kleid",
          "tasche", "v\u00eatements", "chaussures", "veste", "robe", "sac")),
      Map.entry("watches", List.of(
          "watch", "wristwatch", "chronograph", "orologio", "orologi", "uhr", "uhren", "montre", "montres",
          "watchmaking", "watchmaker")),
      Map.entry("home", List.of(
          "furniture", "mobili", "mobile", "divano", "sofa", "couch", "bed", "letto", "mattress",
          "materasso", "desk", "scrivania", "chair", "sedia", "table", "tavolo", "lamp", "lampada",
          "kitchen", "cucina", "garden", "giardino", "diy", "fai da te", "drill", "trapano", "bett",
          "stuhl", "tisch", "lampe", "kuche", "garten", "meuble", "canape", "lit", "chaise", "cuisine",
          "jardin", "bricolage")),
      Map.entry("sports", List.of(
          "bike", "bicycle", "bici", "bicicletta", "e-bike", "ebike", "running", "corsa", "fitness",
          "palestra", "dumbbell", "manubri", "tent", "tenda", "hiking", "trekking", "ski", "sci",
          "snowboard", "fahrrad", "laufschuhe", "zelt", "velo", "course a pied", "tente")),
      Map.entry("books", List.of("book", "libro", "novel", "romanzo", "textbook", "manuale", "buch", "livre")),
      Map.entry("auto", List.of(
          "car", "auto", "automobile", "tire", "tyre", "pneumatici", "pneumatico", "motorcycle", "moto",
          "scooter", "reifen", "voiture", "pneu"))
  );

  static String normalize(String text) {
    String n = Normalizer.normalize(text, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
    return n.replace("\u00df", "ss").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
  }

  private static String stem(String token) {
    return token.length() > 3 && token.endsWith("s") && !token.endsWith("ss") ? token.substring(0, token.length() - 1) : token;
  }

  public static String classifyVertical(ShoppingConfig config) {
    String text = normalize((config.category != null ? config.category : "") + " " + (config.purpose != null ? config.purpose : ""));
    if (text.isEmpty()) return "general";
    Set<String> tokens = new HashSet<>(List.of(text.split(" ")));
    Set<String> stems = new HashSet<>();
    for (String t : tokens) stems.add(stem(t));
    String best = "general";
    int bestScore = 0;
    for (String vertical : VERTICAL_ORDER) {
      int score = 0;
      for (String keyword : VERTICAL_KEYWORDS.get(vertical)) {
        if (keyword.contains(" ")) {
          if ((" " + text + " ").contains(" " + keyword + " ")) score += 2;
        } else if (tokens.contains(keyword) || stems.contains(keyword) || stems.contains(stem(keyword))) {
          score += 1;
        }
      }
      if (score > bestScore) { bestScore = score; best = vertical; }
    }
    return best;
  }

  private static SourceHint hint(SourceEntry source) {
    String role = source.roles.stream()
        .filter(r -> r.equals("seller") || r.equals("marketplace"))
        .findFirst().orElse(source.roles.get(0));
    return new SourceHint(source.domain, source.name, role, source.note);
  }

  public static SourcePlan sourcePlan(ShoppingConfig config, List<SourceEntry> catalog) {
    String vertical = classifyVertical(config);
    List<SourceEntry> active = catalog.stream().filter(s -> !Boolean.FALSE.equals(s.enabled)).toList();
    List<SourceEntry> matched = active.stream()
        .filter(s -> s.verticals.contains(vertical) && s.countryMatches(config.country))
        .sorted(Comparator.comparingInt((SourceEntry s) -> -s.priority).thenComparing(s -> s.name))
        .toList();
    Map<String, Set<String>> rolesByDomain = new HashMap<>();
    for (SourceEntry s : catalog) {
      rolesByDomain.computeIfAbsent(s.domain, d -> new HashSet<>()).addAll(s.roles);
    }
    List<String> nonSeller = new ArrayList<>();
    for (var e : rolesByDomain.entrySet()) {
      if (!e.getValue().contains("seller") && !e.getValue().contains("marketplace")) nonSeller.add(e.getKey());
    }
    return new SourcePlan(vertical,
        matched.stream().filter(s -> s.roles.contains("seller") || s.roles.contains("marketplace")).limit(MAX_SELLERS).map(Sources::hint).toList(),
        matched.stream().filter(s -> s.roles.contains("spec")).limit(MAX_SPECS).map(Sources::hint).toList(),
        matched.stream().filter(s -> s.roles.contains("review") || s.roles.contains("comparison")).limit(MAX_REFERENCES).map(Sources::hint).toList(),
        nonSeller);
  }

  public static SourcePlan sourcePlan(ShoppingConfig config) { return sourcePlan(config, List.of()); }

  /** Validate one catalog entry; returns issues (empty = valid). Mirrors SourceEntrySchema. */
  public static List<String> validateEntryIssues(SourceEntry e) {
    List<String> issues = new ArrayList<>();
    if (e.domain == null || !Pattern.compile("^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,}$", Pattern.CASE_INSENSITIVE).matcher(e.domain.trim()).matches()
        || e.domain.trim().length() < 3 || e.domain.trim().length() > 253) issues.add("domain: invalid domain");
    if (e.name == null || e.name.isBlank() || e.name.trim().length() > 120) issues.add("name: invalid name");
    if (e.roles == null || e.roles.isEmpty() || e.roles.size() > ROLES.size()) issues.add("roles: invalid roles");
    else {
      if (new HashSet<>(e.roles).size() != e.roles.size()) issues.add("roles: roles must be unique");
      for (String r : e.roles) if (!ROLES.contains(r)) issues.add("roles: unknown role " + r);
    }
    if (e.verticals == null || e.verticals.isEmpty() || e.verticals.size() > 30) issues.add("verticals: invalid verticals");
    else {
      if (new HashSet<>(e.verticals).size() != e.verticals.size()) issues.add("verticals: verticals must be unique");
      for (String v : e.verticals) {
        if (v == null || v.isBlank() || v.trim().length() > 60 || !Pattern.compile("^[a-z][a-z0-9_]*$").matcher(v.trim()).matches()) {
          issues.add("verticals: invalid vertical " + v);
        }
      }
    }
    if (e.countries == null) issues.add("countries: required");
    else if ("global".equals(e.countries)) { /* ok */ }
    else if (e.countries instanceof List<?> list) {
      if (list.isEmpty() || list.size() > 60) issues.add("countries: invalid countries");
      for (Object c : list) {
        if (!(c instanceof String s) || !Pattern.compile("^[A-Z]{2}$").matcher(s).matches()) issues.add("countries: invalid country " + c);
      }
      if (new HashSet<>(list).size() != list.size()) issues.add("countries: countries must be unique");
    } else issues.add("countries: invalid countries");
    if (e.priority < 1 || e.priority > 3) issues.add("priority: must be 1, 2 or 3");
    if (e.note != null && e.note.trim().length() > 300) issues.add("note: too long");
    return issues;
  }

  public record CatalogIssue(int index, String domain, String path, String code, String message) {}

  public static class CatalogValidationException extends RuntimeException {
    public final List<CatalogIssue> issues;
    public CatalogValidationException(List<CatalogIssue> issues) {
      super("Source catalog validation failed with " + issues.size() + " issue(s).");
      this.issues = issues;
    }
  }

  /** Validate the whole payload; normalize domain to lowercase and trim fields like the Zod schema. */
  public static List<SourceEntry> validateSourceCatalog(List<SourceEntry> entries) {
    List<CatalogIssue> issues = new ArrayList<>();
    Map<String, Integer> firstIndex = new HashMap<>();
    List<SourceEntry> parsed = new ArrayList<>();
    for (int i = 0; i < entries.size(); i++) {
      SourceEntry e = entries.get(i);
      List<String> problems = validateEntryIssues(e);
      if (!problems.isEmpty()) {
        for (String p : problems) {
          int colon = p.indexOf(':');
          issues.add(new CatalogIssue(i, e.domain, p.substring(0, colon), "invalid",
              p.substring(colon + 2)));
        }
        continue;
      }
      e.domain = e.domain.trim().toLowerCase(Locale.ROOT);
      e.name = e.name.trim();
      if (e.note != null) e.note = e.note.trim();
      Integer seen = firstIndex.get(e.domain);
      if (seen != null) {
        issues.add(new CatalogIssue(i, e.domain, "domain", "duplicate_domain",
            "Duplicate domain; first seen at entries[" + seen + "]"));
        continue;
      }
      firstIndex.put(e.domain, i);
      parsed.add(e);
    }
    if (!issues.isEmpty()) throw new CatalogValidationException(issues);
    return parsed;
  }

  public static boolean hostInDomains(String host, List<String> domains) {
    String normalized = host.toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
    for (String d : domains) {
      if (normalized.equals(d) || normalized.endsWith("." + d)) return true;
    }
    return false;
  }

  public static String hostOf(String url) {
    try {
      String host = URI.create(url).getHost();
      return host == null ? null : host.toLowerCase(Locale.ROOT).replaceAll("\\.$", "");
    } catch (Exception e) {
      return null;
    }
  }

  public static boolean isNonSellerHost(String url, SourcePlan plan) {
    String host = hostOf(url);
    return host != null && hostInDomains(host, plan.nonSellerDomains());
  }

  public static boolean isPlannedSellerHost(String url, SourcePlan plan) {
    String host = hostOf(url);
    if (host == null) return false;
    List<String> domains = plan.sellers().stream().map(SourceHint::domain).toList();
    return hostInDomains(host, domains);
  }

  /** domain -> countries ("global" or list), across all verticals; disabled entries still count. */
  public static Map<String, Object> sellerMarkets(List<SourceEntry> catalog) {
    Map<String, Object> markets = new LinkedHashMap<>();
    for (SourceEntry s : catalog) {
      if (!s.roles.contains("seller") && !s.roles.contains("marketplace")) continue;
      Object known = markets.get(s.domain);
      if ("global".equals(known) || "global".equals(s.countries)) {
        markets.put(s.domain, "global");
      } else {
        List<String> merged = new ArrayList<>();
        if (known instanceof List<?> list) for (Object o : list) merged.add((String) o);
        for (String c : s.countryList()) if (!merged.contains(c)) merged.add(c);
        markets.put(s.domain, merged);
      }
    }
    return markets;
  }

  private static final Set<String> GENERIC_COUNTRY_DOMAINS =
      Set.of("AI", "CC", "CO", "FM", "GG", "IO", "LY", "ME", "TO", "TV", "WS");

  public static SellerMarket sellerMarketFor(String url, Map<String, Object> markets) {
    String host = hostOf(url);
    if (host == null) return null;
    String best = null;
    for (String d : markets.keySet()) {
      if (hostInDomains(host, List.of(d)) && (best == null || d.length() > best.length())) best = d;
    }
    if (best != null) return new SellerMarket(markets.get(best), "source_catalog");
    String[] parts = host.split("\\.");
    String label = parts[parts.length - 1].toUpperCase(Locale.ROOT);
    String country = "UK".equals(label) ? "GB" : label;
    if (country.length() != 2 || GENERIC_COUNTRY_DOMAINS.contains(country)
        || CountryCurrencies.currencyForCountry(country) == null) return null;
    return new SellerMarket(List.of(country), "domain");
  }
}
