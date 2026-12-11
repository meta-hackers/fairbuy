package com.fairbuy.images;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import static java.util.Map.entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.fairbuy.config.Logger;
import com.fairbuy.core.Currencies;
import com.fairbuy.core.Evidence;
import com.fairbuy.core.FinalPrice;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Offer;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.images.ProductImages.Page;
import tools.jackson.databind.JsonNode;

/**
 * Confirms extracted offers against seller pages — port of backend/src/offer-verification.ts.
 * Extraction quotes are checked against the research notes, so a price/stock claim
 * there is not evidence the page says it.
 */
public class OfferVerification {
  public static final String UNCONFIRMED_PRICE = "Price could not be confirmed on the seller page";
  public static final long PAGE_CHECK_TIMEOUT_MS = 8000;

  public record PagePrice(double amount, String currency) {}
  public record PageEvidence(List<PagePrice> prices, String availability, String text) {}

  @FunctionalInterface
  public interface PageReader {
    Page readPage(String url, Supplier<Boolean> cancelled);
  }

  public record Verified(Offer offer, String outcome) {}

  /** "69857", "69857.00", "69.857" or "1.299,90" as major units. */
  public static Double parsePageAmount(String value) {
    String raw = value.replaceAll("[^\\d.,]", "");
    if (!raw.matches(".*\\d.*")) return null;
    int last = Math.max(raw.lastIndexOf('.'), raw.lastIndexOf(','));
    if (last < 0) return Double.parseDouble(raw);
    String tail = raw.substring(last + 1);
    if (!tail.isEmpty() && tail.length() <= 2) {
      String intPart = raw.substring(0, last).replaceAll("[.,]", "");
      return Double.parseDouble(intPart + "." + tail);
    }
    return Double.parseDouble(raw.replaceAll("[.,]", ""));
  }

  private static String availabilityOf(Object value) {
    String text = String.valueOf(value == null ? "" : value).toLowerCase();
    if (text.matches(".*(outofstock|soldout|discontinued).*")) return "sold_out";
    if (text.matches(".*(instock|limitedavailability|onlineonly|instoreonly).*")) return "available";
    return null;
  }

  private static String currencyOf(Object value) {
    if (value == null) return null;
    String s = String.valueOf(value).trim().toUpperCase();
    return Currencies.isSupported(s) ? s : null;
  }

  public static PageEvidence pagePriceEvidence(String html) {
    List<PagePrice> prices = new ArrayList<>();
    String[] availability = {null};
    java.util.function.Consumer<JsonNode> visit = new java.util.function.Consumer<>() {
      @Override public void accept(JsonNode node) { visitNode(node, prices, availability); }
    };
    Matcher scripts = Pattern.compile(
        "<script[^>]+type=[\"']application/ld\\+json[\"'][^>]*>([\\s\\S]*?)</script>",
        Pattern.CASE_INSENSITIVE).matcher(html);
    while (scripts.find()) {
      try {
        JsonNode parsed = JsonUtils.MAPPER.readTree(scripts.group(1).trim());
        visit.accept(parsed);
      } catch (Exception ignored) { }
    }
    if (prices.isEmpty()) {
      String amount = meta(html, List.of("product:price:amount", "og:price:amount", "price"));
      String currency = meta(html, List.of("product:price:currency", "og:price:currency", "priceCurrency"));
      addPrice(prices, amount, currency);
    }
    if (availability[0] == null) {
      String metaAvail = meta(html, List.of("product:availability", "og:availability", "availability"));
      if (metaAvail == null) {
        Matcher m = Pattern.compile("itemprop=[\"']availability[\"'][^>]*(?:href|content)=[\"']([^\"']+)[\"']",
            Pattern.CASE_INSENSITIVE).matcher(html);
        if (m.find()) metaAvail = m.group(1);
      }
      availability[0] = availabilityOf(metaAvail);
    }
    String text = ProductImages.decodeHtmlEntities(html
        .replaceAll("(?is)<script[\\s\\S]*?</script>|<style[\\s\\S]*?</style>", " ")
        .replaceAll("<[^>]+>", " ")).replaceAll("\\s+", " ");
    return new PageEvidence(prices, availability[0], text);
  }

  private static void visitNode(JsonNode node, List<PagePrice> prices, String[] availability) {
    if (node == null || node.isNull()) return;
    if (node.isArray()) {
      for (JsonNode item : node) visitNode(item, prices, availability);
      return;
    }
    if (!node.isObject()) return;
    String type = node.path("@type").isTextual() ? node.path("@type").asString() : node.path("@type").toString();
    // TS String(item['@type'] ?? '') with regex test; arrays stringify with commas - approximate:
    if (node.path("@type").isArray()) {
      StringBuilder sb = new StringBuilder();
      for (JsonNode t : node.path("@type")) sb.append(t.asString());
      type = sb.toString();
    }
    if (type.matches(".*Offer.*")) {
      JsonNode priceNode = node.has("price") ? node.get("price") : node.get("lowPrice");
      addPrice(prices,
          priceNode == null || priceNode.isNull() ? null : priceNode.isNumber() ? String.valueOf(priceNode.doubleValue()) : priceNode.asString(null),
          node.path("priceCurrency").isTextual() ? node.path("priceCurrency").asString() : null);
      if (availability[0] == null && node.path("availability").isTextual()) {
        availability[0] = availabilityOf(node.path("availability").asString());
      }
    }
    for (var entry : node.properties()) {
      JsonNode v = entry.getValue();
      if (v != null && (v.isObject() || v.isArray())) visitNode(v, prices, availability);
    }
  }

  private static void addPrice(List<PagePrice> prices, String amountValue, String currencyValue) {
    String currency = currencyOf(currencyValue);
    if (currency == null || amountValue == null) return;
    Double amount = parsePageAmount(amountValue);
    if (amount != null && Double.isFinite(amount) && amount > 0) prices.add(new PagePrice(amount, currency));
  }

  private static String meta(String html, List<String> names) {
    for (String name : names) {
      String escaped = name.replaceAll("([.:])", "\\\\$1");
      Matcher tag = Pattern.compile("<meta[^>]+(?:property|name|itemprop)=[\"']" + escaped + "[\"'][^>]*>",
          Pattern.CASE_INSENSITIVE).matcher(html);
      if (!tag.find()) continue;
      Matcher content = Pattern.compile("content=[\"']([^\"']*)[\"']", Pattern.CASE_INSENSITIVE).matcher(tag.group());
      if (content.find()) return ProductImages.decodeHtmlEntities(content.group(1));
    }
    return null;
  }

  private static final Map<String, List<String>> SYMBOLS = Map.ofEntries(
      Map.entry("EUR", List.of("\u20ac")), Map.entry("GBP", List.of("\u00a3")),
      Map.entry("USD", List.of("$", "US$")), Map.entry("CLP", List.of("$")),
      Map.entry("MXN", List.of("$")), Map.entry("ARS", List.of("$")), Map.entry("COP", List.of("$")),
      Map.entry("AUD", List.of("$", "A$")), Map.entry("CAD", List.of("$", "C$")),
      Map.entry("NZD", List.of("$")), Map.entry("SGD", List.of("$", "S$")), Map.entry("HKD", List.of("$", "HK$")),
      Map.entry("JPY", List.of("\u00a5", "\u5186")), Map.entry("CNY", List.of("\u00a5", "\u5143")),
      Map.entry("INR", List.of("\u20b9")), Map.entry("BRL", List.of("R$")), Map.entry("KRW", List.of("\u20a9")));

  private static String escape(String s) { return Pattern.quote(s); }

  /** Whether visible page text shows this amount next to a marker of its currency. */
  public static boolean textShowsPrice(String text, double amount, String currency) {
    long whole = (long) amount; // amounts are non-negative prices; truncation matches Math.trunc
    java.util.function.Function<Character, String> grouped = sep -> {
      String digits = Long.toString(whole);
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < digits.length(); i++) {
        if (i > 0 && (digits.length() - i) % 3 == 0) sb.append(sep);
        sb.append(digits.charAt(i));
      }
      return sb.toString();
    };
    int cents = (int) Math.round((amount - whole) * 100);
    Set<String> numberSet = new LinkedHashSet<>();
    for (char sep : new char[]{'\0', '.', ',', ' ', '\u00a0', '\''}) {
      String n = sep == '\0' ? Long.toString(whole) : grouped.apply(sep);
      if (cents != 0) {
        numberSet.add(n + "." + String.format("%02d", cents));
        numberSet.add(n + "," + String.format("%02d", cents));
      } else {
        numberSet.add(n);
        numberSet.add(n + ".00");
        numberSet.add(n + ",00");
        numberSet.add(n + ",-");
      }
    }
    List<String> markers = new ArrayList<>();
    markers.add(currency);
    markers.addAll(SYMBOLS.getOrDefault(currency, List.of()));
    String markersRegex = String.join("|", markers.stream().map(OfferVerification::escape).toList());
    String amountsRegex = String.join("|", numberSet.stream().map(OfferVerification::escape).toList());
    Pattern p = Pattern.compile(
        "(?:(?:" + markersRegex + ")\\s?(?:(?:" + amountsRegex + "))(?!\\d))|(?<![\\d.,])(?:(?:" + amountsRegex + "))\\s?(?:(?:" + markersRegex + "))",
        Pattern.CASE_INSENSITIVE);
    return p.matcher(text).find();
  }

  /** Apply page evidence to an offer (pure). */
  public static Verified applyPageEvidence(Offer offer, PageEvidence evidence) {
    return applyPageEvidence(offer, evidence, Instant.now().toString());
  }

  public static Verified applyPageEvidence(Offer offer, PageEvidence evidence, String at) {
    Offer next = JsonUtils.deepCopy(offer);
    next.availability = evidence != null && evidence.availability() != null ? evidence.availability()
        : ("available".equals(offer.availability) ? "unknown" : offer.availability);
    Set<String> missing = new LinkedHashSet<>();
    for (String m : next.missing) if (!UNCONFIRMED_PRICE.equals(m)) missing.add(m);
    if ("unknown".equals(next.availability)) missing.add("Availability");

    Map<String, PagePrice> dedup = new LinkedHashMap<>();
    if (evidence != null) for (PagePrice p : evidence.prices()) dedup.put(p.currency() + " " + p.amount(), p);
    List<PagePrice> pagePrices = new ArrayList<>(dedup.values());
    PagePrice structured = pagePrices.stream()
        .filter(p -> p.currency().equals(offer.price.currency) && offer.price.amountCents != null
            && Math.round(p.amount() * 100) == offer.price.amountCents)
        .findFirst().orElse(pagePrices.size() == 1 ? pagePrices.get(0) : null);

    if (evidence == null) {
      next.priceSource = "unconfirmed";
      if (offer.price.amountCents != null) missing.add(UNCONFIRMED_PRICE);
      next.missing = new ArrayList<>(missing);
      return new Verified(next, "unconfirmed");
    }
    java.util.function.Supplier<Verified> unconfirmed = () -> {
      next.price = new FinalPrice(offer.price.currency, null);
      next.priceSource = "unconfirmed";
      missing.add(UNCONFIRMED_PRICE);
      next.missing = new ArrayList<>(missing);
      return new Verified(next, "unconfirmed");
    };
    if (structured != null) {
      long amountCents = Math.round(structured.amount() * 100);
      boolean same = structured.currency().equals(offer.price.currency) && offer.price.amountCents != null
          && amountCents == offer.price.amountCents;
      next.price = new FinalPrice(structured.currency(), amountCents);
      next.priceSource = "seller_page";
      missing.remove("Final listed price");
      if (!same) {
        next.evidence = new ArrayList<>(next.evidence);
        next.evidence.add(new Evidence("url", offer.provenanceUrl,
            "Seller page lists " + structured.currency() + " " + trimAmount(structured.amount()), at));
      }
      next.missing = new ArrayList<>(missing);
      return new Verified(next, same ? "confirmed" : "corrected");
    }
    if (offer.price.amountCents != null
        && textShowsPrice(evidence.text(), offer.price.amountCents / 100.0, offer.price.currency)) {
      next.priceSource = "seller_page";
      next.missing = new ArrayList<>(missing);
      return new Verified(next, "confirmed");
    }
    return unconfirmed.get();
  }

  private static String trimAmount(double amount) {
    if (amount == Math.rint(amount)) return Long.toString((long) amount);
    return Double.toString(amount);
  }

  /** Reads each live offer's seller page once and applies what it shows; fixtures pass through. */
  public static class Verifier {
    private final PageReader reader;
    private final Supplier<Boolean> cancelled;
    private final Map<String, CompletableFuture<PageEvidence>> pages = new ConcurrentHashMap<>();

    public Verifier(PageReader reader, Supplier<Boolean> cancelled) {
      this.reader = reader;
      this.cancelled = cancelled;
    }

    public Offer verify(Offer offer) {
      if (!"live".equals(offer.mode)) return offer;
      long started = System.currentTimeMillis();
      PageEvidence evidence;
      try {
        evidence = pages.computeIfAbsent(offer.provenanceUrl, url -> CompletableFuture.supplyAsync(() -> {
          long deadline = System.currentTimeMillis() + PAGE_CHECK_TIMEOUT_MS;
          Supplier<Boolean> bound = () -> (cancelled != null && cancelled.get())
              || System.currentTimeMillis() > deadline;
          try {
            Page page = reader.readPage(url, bound);
            return page != null ? pagePriceEvidence(page.html()) : null;
          } catch (RuntimeException e) {
            return null;
          }
        })).join();
      } catch (RuntimeException e) {
        evidence = null;
      }
      Verified result = applyPageEvidence(offer, evidence);
      Map<String, Object> fields = new LinkedHashMap<>();
      try {
        String domain = java.net.URI.create(offer.provenanceUrl).getHost();
        if (domain != null) fields.put("domain", domain);
      } catch (Exception ignored) { }
      fields.put("durationMs", (int) (System.currentTimeMillis() - started));
      if ("unconfirmed".equals(result.outcome())) {
        fields.put("reason", evidence != null ? "not_on_page" : "unavailable");
      }
      DiagnosticStore.record("offer.verification." + result.outcome(),
          "unconfirmed".equals(result.outcome()) ? "warn" : "info", fields);
      return result.offer();
    }
  }
}
