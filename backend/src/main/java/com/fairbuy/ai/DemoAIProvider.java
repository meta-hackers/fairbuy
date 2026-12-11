package com.fairbuy.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.fairbuy.core.AttrValue;
import com.fairbuy.core.ChatMessage;
import com.fairbuy.core.Currencies;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.Evidence;
import com.fairbuy.core.Field;
import com.fairbuy.core.FinalPrice;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.Requirement;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.Validators;

/** Explicit offline scripted preview; NEVER an automatic fallback for live AI. Port of ai/demo.ts. */
public class DemoAIProvider implements AIProvider {

  public static String productId(String name) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      String normalized = name.toLowerCase().replaceAll("[^\\p{L}\\p{N}]", "");
      return HexFormat.of().formatHex(md.digest(normalized.getBytes(StandardCharsets.UTF_8))).substring(0, 20);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Override public void ensureConfigured() {}

  @Override
  public Validators.ConversationResult converse(String phase, List<ChatMessage> messages, ShoppingConfig current) {
    ShoppingConfig config = JsonUtils.deepCopy(current);
    List<ChatMessage> users = messages.stream().filter(m -> "user".equals(m.role)).toList();
    String text = String.join(" ", users.stream().map(m -> m.content).toList());
    config.category = "laptop";
    config.purpose = users.isEmpty() ? "Everyday development" : users.get(0).content.substring(0, Math.min(500, users.get(0).content.length()));
    if (Pattern.compile("italy|italia|milan", Pattern.CASE_INSENSITIVE).matcher(text).find()) {
      if (!"IT".equals(config.country)) config.city = null;
      config.country = "IT"; config.currency = "EUR";
    }
    if (Pattern.compile("switzerland|zurich|swiss", Pattern.CASE_INSENSITIVE).matcher(text).find()) {
      if (!"CH".equals(config.country)) config.city = null;
      config.country = "CH"; config.currency = "CHF";
    }
    String latest = users.isEmpty() ? "" : users.get(users.size() - 1).content;
    // Latest explicit currency code wins, mirroring the TS demo.
    List<String> codes = new ArrayList<>();
    Matcher cm = Pattern.compile("\\b[A-Z]{3}\\b", Pattern.CASE_INSENSITIVE).matcher(latest);
    while (cm.find()) codes.add(cm.group().toUpperCase());
    java.util.Collections.reverse(codes);
    for (String code : codes) {
      if (Currencies.isSupported(code)) { config.currency = code; break; }
    }
    Matcher budget = Pattern.compile("(?:\u20ac|EUR|CHF|budget|max|under)\\s*(\\d{2,5})", Pattern.CASE_INSENSITIVE).matcher(text);
    if (!budget.find()) {
      budget = Pattern.compile("(\\d{2,5})\\s*(?:\u20ac|EUR|CHF)", Pattern.CASE_INSENSITIVE).matcher(text);
      if (budget.find()) config.budgetMax = Double.parseDouble(budget.group(1));
    } else {
      config.budgetMax = Double.parseDouble(budget.group(1));
    }
    if (config.requirements == null || config.requirements.isEmpty()) {
      config.requirements = List.of(new Requirement("At least 16 GB RAM", false, "ramGb", ">=", 16, "GB"));
    }
    boolean ready = config.country != null;
    String reply;
    if ("configure".equals(phase)) {
      reply = "Scripted preview: your manual settings are preserved. In live mode a smaller AI model incorporates this additional requirement.";
    } else if (ready) {
      reply = "Your example brief is ready. Review the budget and requirements in Configure, then explore the fictional laptop catalog.";
    } else {
      reply = "This is a scripted preview with fictional laptops, not a live AI. In which country will you shop? Try \u201cItaly, budget \u20ac700\u201d.";
    }
    return new Validators.ConversationResult(reply, config, ready,
        ready ? List.of() : List.of("Country"), null);
  }

  @Override
  public Validators.LearnedResult learn(DiscoveryContext context, String reason, Product product) {
    String label = reason.substring(0, Math.min(300, reason.length()));
    return new Validators.LearnedResult(
        List.of(new Requirement(label, false, null, null, null, null)),
        "Feedback added to the fresh search.");
  }

  @Override
  public DiscoveryResult discover(DiscoveryContext context, Consumer<DiscoveryResult> onProgress,
                                  Consumer<String> onActivity, Supplier<Boolean> cancelled) {
    if (onActivity != null) {
      onActivity.accept("Comparing the fictional preview catalog with your requirements. No live websites are searched.");
    }
    String[] names = {"Aster 14", "Kite Studio 15", "Nori Air 13", "Vale Pro 14", "Moss Book 14", "Fern Studio 14"};
    String[] summaries = {
        "A balanced refurbished notebook for everyday work.",
        "More memory and a larger screen, with extra weight.",
        "A small, light notebook with less memory.",
        "A premium notebook with room to grow.",
        "A compact notebook with a mid-range price.",
        "An everyday notebook with a little more storage."};
    int[] rams = {16, 32, 8, 32, 16, 16};
    int[] prices = {59000, 67000, 48000, 82000, 54000, 62000};
    Set<String> discarded = new java.util.HashSet<>();
    for (Product p : context.discardedProducts) discarded.add(p.id);
    List<Product> products = new ArrayList<>();
    for (int i = 0; i < names.length; i++) {
      Product product = new Product();
      product.id = productId(names[i]);
      product.name = names[i];
      product.summary = summaries[i];
      product.why = i == 0
          ? "Its stated 16 GB RAM aligns with the example preference, with a complete fictional final price."
          : "An alternative trade-off in the synthetic catalog. No live recommendation is implied.";
      product.tradeoffs = List.of(i == 2 ? "Only 8 GB RAM; below the example preference."
          : "Battery health is unknown; verify it with the seller.");
      product.imageUrl = null;
      product.offers = new ArrayList<>();
      for (int seller = 0; seller < 2; seller++) {
        Evidence evidence = new Evidence("user_input",
            "Synthetic fixture \u2014 invented for offline preview", null, "2026-01-01T00:00:00.000Z");
        Offer offer = new Offer();
        offer.schemaVersion = 1;
        offer.id = "demo-" + i + "-" + seller;
        offer.category = "laptop";
        offer.mode = "fixture";
        offer.provenanceUrl = "";
        offer.fetchedAt = "2026-01-01T00:00:00.000Z";
        offer.title = names[i];
        offer.seller = seller == 1 ? "Bright Parcel (fictional)" : "Lantern Lane (fictional)";
        offer.availability = "available";
        offer.condition = Field.sellerClaim("refurbished", List.of(evidence));
        offer.price = new FinalPrice(context.config.currency, (long) (prices[i] + seller * 1800));
        offer.attributes = new LinkedHashMap<>();
        offer.attributes.put("ramGb", Field.sellerClaim(
            new AttrValue.NumberVal(rams[i], "GB"), List.of(evidence)));
        offer.missing = List.of("Battery health", "Warranty and returns");
        offer.evidence = List.of(evidence);
        product.offers.add(offer);
      }
      if (!discarded.contains(product.id)) products.add(product);
    }
    String summary = "Synthetic catalog, not current offers. Fresh discovery session with "
        + context.previousProducts.size() + " previously found products and "
        + context.feedback.size() + " feedback entries.";
    if (onProgress != null) {
      for (int i = 0; i < products.size(); i++) {
        onProgress.accept(new DiscoveryResult(new ArrayList<>(products.subList(0, i + 1)), List.of(), summary));
      }
    }
    return new DiscoveryResult(products, List.of(), summary);
  }

  @Override
  public SellerSearchResult findSellers(DiscoveryContext context, Product product,
                                        Consumer<SellerSearchResult> onProgress,
                                        Consumer<String> onActivity, Supplier<Boolean> cancelled) {
    if (onActivity != null) {
      onActivity.accept("Checking the fictional preview catalog for other sellers of the same product. No live websites are searched.");
    }
    SellerSearchResult result = new SellerSearchResult(List.of(), List.of(),
        "No additional fictional sellers of " + product.name + " are in the scripted preview.");
    if (onProgress != null) onProgress.accept(result);
    return result;
  }
}
