package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import com.fairbuy.config.AppError;
import tools.jackson.databind.JsonNode;

/** Input/AI-payload validation mirroring the Zod schemas in packages/core and backend/src/ai/schemas.ts. */
public final class Validators {
  private Validators() {}

  public static class InvalidInput extends AppError {
    public static final String MESSAGE = "Some input is invalid or too long. Please review it.";
    public InvalidInput(String msg) { super(400, MESSAGE, "INVALID_INPUT"); }
  }

  public static class InvalidData extends AppError {
    public InvalidData() { super(502, "The AI returned data that failed validation. Nothing was changed; please retry.", "AI_INVALID_DATA"); }
  }

  // ---- generic node helpers ----

  static JsonNode req(JsonNode node, String field) {
    if (node == null || !node.isObject()) throw new InvalidInput("object expected");
    JsonNode v = node.get(field);
    if (v == null) throw new InvalidInput("missing " + field);
    return v;
  }

  static void strictKeys(JsonNode node, Set<String> allowed) {
    if (node == null || !node.isObject()) throw new InvalidInput("object expected");
    for (String k : node.propertyNames()) {
      if (!allowed.contains(k)) throw new InvalidInput("unknown field " + k);
    }
  }

  static String asString(JsonNode v, int min, int max) {
    if (v == null || !v.isString()) throw new InvalidInput("string expected");
    String s = v.asString();
    if (s.length() < min || s.length() > max) throw new InvalidInput("string length");
    return s;
  }

  static String asTrimmedString(JsonNode v, int min, int max) {
    String s = asString(v, 0, Integer.MAX_VALUE).trim();
    if (s.length() < min || s.length() > max) throw new InvalidInput("string length");
    return s;
  }

  static String asNullableString(JsonNode v, int max) {
    if (v == null || v.isNull()) return null;
    return asString(v, 0, max);
  }

  static boolean asBool(JsonNode v) {
    if (v == null || !v.isBoolean()) throw new InvalidInput("boolean expected");
    return v.booleanValue();
  }

  static double asNumber(JsonNode v) {
    if (v == null || !v.isNumber()) throw new InvalidInput("number expected");
    return v.doubleValue();
  }

  static String asCurrency(JsonNode v) {
    String s = asString(v, 1, 3);
    if (!Currencies.isSupported(s)) throw new InvalidInput("currency");
    return s;
  }

  static String asNullableCurrency(JsonNode v) {
    if (v == null || v.isNull()) return null;
    return asCurrency(v);
  }

  public record LearnInput(@JsonProperty(required = true) @Size(max = 100) String productId,
                           @NotEmpty @Size(max = 2000) String reason) {
    public LearnInput { if (reason != null) reason = reason.trim(); }
  }

  public static void requireUuid(String value) {
    try { java.util.UUID.fromString(value); }
    catch (Exception e) { throw new InvalidInput("uuid"); }
  }

  public static String productIdParam(String v) {
    if (v == null || v.isBlank() || v.length() > 100) throw new InvalidInput("productId");
    return v;
  }

  // ---- ShoppingConfig ----

  public static Requirement requirement(JsonNode node) {
    if (node == null || !node.isObject()) throw new InvalidInput("requirement");
    Requirement r = new Requirement();
    r.label = asString(req(node, "label"), 1, 300);
    r.hard = asBool(req(node, "hard"));
    JsonNode attr = req(node, "attribute");
    r.attribute = attr.isNull() ? null : asString(attr, 0, 80);
    JsonNode op = req(node, "op");
    if (op.isNull()) r.op = null;
    else {
      r.op = asString(op, 1, 2);
      if (!Set.of(">=", "<=", "=").contains(r.op)) throw new InvalidInput("op");
    }
    JsonNode val = req(node, "value");
    r.value = jsonToJavaValue(val, 300);
    JsonNode unit = req(node, "unit");
    r.unit = unit.isNull() ? null : asString(unit, 0, 40);
    return r;
  }

  static Object jsonToJavaValue(JsonNode v, int maxString) {
    if (v == null || v.isNull()) return null;
    if (v.isNumber()) {
      if (v.isIntegralNumber()) {
        long l = v.longValue();
        if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return (int) l;
        return l;
      }
      return v.doubleValue();
    }
    if (v.isString()) {
      if (v.asString().length() > maxString) throw new InvalidInput("value string");
      return v.asString();
    }
    if (v.isBoolean()) return v.booleanValue();
    throw new InvalidInput("value type");
  }

  public static ShoppingConfig config(JsonNode node) {
    if (node == null || !node.isObject()) throw new InvalidInput("config");
    ShoppingConfig c = new ShoppingConfig();
    JsonNode category = req(node, "category");
    c.category = category.isNull() ? null : asString(category, 0, 100);
    JsonNode purpose = req(node, "purpose");
    c.purpose = purpose.isNull() ? null : asString(purpose, 0, 500);
    JsonNode bMin = node.get("budgetMin");
    if (bMin == null || bMin.isNull()) c.budgetMin = null;
    else {
      double v = asNumber(bMin);
      if (v < 0 || v > 1_000_000) throw new InvalidInput("budgetMin");
      c.budgetMin = v;
    }
    JsonNode bMax = req(node, "budgetMax");
    if (bMax.isNull()) c.budgetMax = null;
    else {
      double v = asNumber(bMax);
      if (v <= 0 || v > 1_000_000) throw new InvalidInput("budgetMax");
      c.budgetMax = v;
    }
    c.budgetHard = asBool(req(node, "budgetHard"));
    c.currency = asCurrency(req(node, "currency"));
    JsonNode country = req(node, "country");
    if (country.isNull()) c.country = null;
    else {
      c.country = asString(country, 2, 2);
      if (!c.country.matches("^[A-Z]{2}$")) throw new InvalidInput("country");
    }
    JsonNode city = req(node, "city");
    c.city = city.isNull() ? null : asString(city, 0, 120);
    JsonNode reqs = req(node, "requirements");
    if (reqs == null || !reqs.isArray() || reqs.size() > 20) throw new InvalidInput("requirements");
    c.requirements = new ArrayList<>();
    for (JsonNode r : reqs) c.requirements.add(requirement(r));
    if (c.budgetMin != null && c.budgetMax != null && c.budgetMin > c.budgetMax) throw new InvalidInput("budgetMin>budgetMax");
    return c;
  }

  // ---- AI payloads (failures become AI_INVALID_DATA in provider layer) ----

  public record ConversationResult(String reply, ShoppingConfig config, boolean ready,
                                     List<String> missing, AskQuestion question) {}

  public static ConversationResult conversationResult(JsonNode node) {
    try {
      String reply = asString(req(node, "reply"), 1, 4000);
      ShoppingConfig config = config(req(node, "config"));
      boolean ready = asBool(req(node, "ready"));
      JsonNode missingNode = req(node, "missing");
      if (!missingNode.isArray() || missingNode.size() > 8) throw new InvalidInput("missing");
      List<String> missing = new ArrayList<>();
      for (JsonNode m : missingNode) missing.add(asString(m, 0, 200));
      AskQuestion question = null;
      JsonNode q = node.get("question");
      if (q != null && !q.isNull()) question = askQuestion(q);
      return new ConversationResult(reply, config, ready, missing, question);
    } catch (InvalidInput e) {
      throw new InvalidData();
    }
  }

  public static AskQuestion askQuestion(JsonNode node) {
    AskQuestion q = new AskQuestion();
    q.prompt = asString(req(node, "prompt"), 1, 300);
    JsonNode opts = req(node, "options");
    if (!opts.isArray() || opts.size() < 2 || opts.size() > 6) throw new InvalidInput("options");
    q.options = new ArrayList<>();
    Set<String> ids = new HashSet<>();
    for (JsonNode o : opts) {
      String id = asString(req(o, "id"), 1, 40);
      String label = asString(req(o, "label"), 1, 160);
      if (!ids.add(id)) throw new InvalidInput("duplicate option id");
      q.options.add(new AskQuestion.Option(id, label));
    }
    q.multiSelect = asBool(req(node, "multiSelect"));
    JsonNode aft = node.get("allowFreeText");
    q.allowFreeText = aft == null ? true : asBool(aft);
    return q;
  }

  public record LearnedResult(List<Requirement> requirements, String summary) {}

  public static LearnedResult learnedResult(JsonNode node) {
    try {
      JsonNode reqs = req(node, "requirements");
      if (!reqs.isArray() || reqs.size() > 5) throw new InvalidInput("requirements");
      List<Requirement> out = new ArrayList<>();
      for (JsonNode r : reqs) out.add(requirement(r));
      String summary = asString(req(node, "summary"), 0, 1000);
      return new LearnedResult(out, summary);
    } catch (InvalidInput e) {
      throw new InvalidData();
    }
  }

  // ---- Extraction ----

  public record ExtractedAttribute(String key, String text, Double number, Boolean bool, String unit, String quote) {}
  public record ExtractedOffer(String url, String seller, Double price, String currency, String availability,
                               String condition, String quote, List<ExtractedAttribute> attributes, List<String> missing) {}
  public record ExtractedProduct(String name, String summary, String why, List<String> tradeoffs,
                                 String imageUrl, List<ExtractedOffer> offers) {}
  public record Extraction(String summary, List<ExtractedProduct> products) {}

  public static ExtractedOffer extractedOffer(JsonNode node) {
    String url = asString(req(node, "url"), 0, 2000);
    String seller = asString(req(node, "seller"), 0, 150);
    JsonNode priceNode = req(node, "price");
    Double price = priceNode.isNull() ? null : asNumber(priceNode);
    if (price != null && (price < 0 || price > 10_000_000_000.0)) throw new InvalidInput("price");
    String currency = asCurrency(req(node, "currency"));
    String availability = asString(req(node, "availability"), 1, 20);
    if (!Set.of("available", "sold_out", "unknown").contains(availability)) throw new InvalidInput("availability");
    String condition = asString(req(node, "condition"), 1, 20);
    if (!Set.of("new", "refurbished", "used", "unknown").contains(condition)) throw new InvalidInput("condition");
    String quote = asString(req(node, "quote"), 0, 1200);
    JsonNode attrs = req(node, "attributes");
    if (!attrs.isArray() || attrs.size() > 25) throw new InvalidInput("attributes");
    List<ExtractedAttribute> attributes = new ArrayList<>();
    for (JsonNode a : attrs) {
      String key = asString(req(a, "key"), 0, 80);
      JsonNode text = req(a, "text");
      String textV = text.isNull() ? null : asString(text, 0, 300);
      JsonNode num = req(a, "number");
      Double numV = num.isNull() ? null : asNumber(num);
      JsonNode bool = req(a, "boolean");
      Boolean boolV = bool.isNull() ? null : asBool(bool);
      JsonNode unit = req(a, "unit");
      String unitV = unit.isNull() ? null : asString(unit, 0, 40);
      String attrQuote = asString(req(a, "quote"), 0, 800);
      attributes.add(new ExtractedAttribute(key, textV, numV, boolV, unitV, attrQuote));
    }
    JsonNode missing = req(node, "missing");
    if (!missing.isArray() || missing.size() > 15) throw new InvalidInput("missing");
    List<String> missingList = new ArrayList<>();
    for (JsonNode m : missing) missingList.add(asString(m, 0, 200));
    return new ExtractedOffer(url, seller, price, currency, availability, condition, quote, attributes, missingList);
  }

  public static ExtractedProduct extractedProduct(JsonNode node) {
    String name = asString(req(node, "name"), 1, 200);
    String summary = asString(req(node, "summary"), 0, 1200);
    String why = asString(req(node, "why"), 0, 600);
    JsonNode tradeoffs = req(node, "tradeoffs");
    if (!tradeoffs.isArray() || tradeoffs.size() > 6) throw new InvalidInput("tradeoffs");
    List<String> tf = new ArrayList<>();
    for (JsonNode t : tradeoffs) tf.add(asString(t, 0, 400));
    JsonNode image = req(node, "imageUrl");
    String imageUrl = image.isNull() ? null : asString(image, 0, 2000);
    JsonNode offers = req(node, "offers");
    if (!offers.isArray() || offers.size() < 1 || offers.size() > 4) throw new InvalidInput("offers");
    List<ExtractedOffer> offerList = new ArrayList<>();
    for (JsonNode o : offers) offerList.add(extractedOffer(o));
    return new ExtractedProduct(name, summary, why, tf, imageUrl, offerList);
  }

  public static Extraction extraction(JsonNode node) {
    try {
      String summary = asString(req(node, "summary"), 0, 3000);
      JsonNode products = req(node, "products");
      if (!products.isArray() || products.size() > 8) throw new InvalidInput("products");
      List<ExtractedProduct> out = new ArrayList<>();
      for (JsonNode p : products) out.add(extractedProduct(p));
      return new Extraction(summary, out);
    } catch (InvalidInput e) {
      throw new InvalidData();
    }
  }

  public record SellerExtraction(String summary, List<ExtractedOffer> offers) {}

  public static SellerExtraction sellerExtraction(JsonNode node) {
    try {
      String summary = asString(req(node, "summary"), 0, 3000);
      JsonNode offers = req(node, "offers");
      if (!offers.isArray() || offers.size() > 8) throw new InvalidInput("offers");
      List<ExtractedOffer> out = new ArrayList<>();
      for (JsonNode o : offers) out.add(extractedOffer(o));
      return new SellerExtraction(summary, out);
    } catch (InvalidInput e) {
      throw new InvalidData();
    }
  }

  /** Parse one streamed extraction product; invalid items are skipped (returns null), mirroring safeParse. */
  public static ExtractedProduct tryExtractedProduct(JsonNode node) {
    try { return extractedProduct(node); } catch (Exception e) { return null; }
  }

  public static ExtractedOffer tryExtractedOffer(JsonNode node) {
    try { return extractedOffer(node); } catch (Exception e) { return null; }
  }

  // ---- Instant classification shape ----

  public static InstantClassification instantClassification(JsonNode node) {
    InstantClassification out = new InstantClassification();
    JsonNode cat = req(node, "category");
    if (!cat.isNull()) {
      strictKeys(cat, Set.of("value", "evidence"));
      out.category = new InstantClassification.NamedValue();
      out.category.value = asString(req(cat, "value"), 1, 80);
      out.category.evidence = asString(req(cat, "evidence"), 1, 240);
    }
    JsonNode budget = req(node, "budget");
    if (!budget.isNull()) {
      strictKeys(budget, Set.of("amount", "currency", "hard", "evidence"));
      out.budget = new InstantClassification.Budget();
      double amount = asNumber(req(budget, "amount"));
      if (amount <= 0 || amount > 1_000_000) throw new InvalidInput("amount");
      out.budget.amount = amount;
      out.budget.currency = asNullableCurrency(req(budget, "currency"));
      out.budget.hard = asBool(req(budget, "hard"));
      out.budget.evidence = asString(req(budget, "evidence"), 1, 240);
    }
    JsonNode cond = req(node, "condition");
    if (!cond.isNull()) {
      strictKeys(cond, Set.of("value", "evidence"));
      out.condition = new InstantClassification.Condition();
      String v = asString(req(cond, "value"), 1, 20);
      if (!Set.of("new", "used", "refurbished").contains(v)) throw new InvalidInput("condition value");
      out.condition.value = v;
      out.condition.evidence = asString(req(cond, "evidence"), 1, 240);
    }
    JsonNode reqs = req(node, "requirements");
    if (!reqs.isArray() || reqs.size() > 5) throw new InvalidInput("requirements");
    out.requirements = new ArrayList<>();
    for (JsonNode r : reqs) {
      strictKeys(r, Set.of("label", "hard", "evidence"));
      var h = new InstantClassification.RequirementHint();
      h.label = asString(req(r, "label"), 1, 100);
      h.hard = asBool(req(r, "hard"));
      h.evidence = asString(req(r, "evidence"), 1, 240);
      out.requirements.add(h);
    }
    JsonNode clar = req(node, "clarification");
    out.clarification = clar.isNull() ? null : asString(clar, 1, 180);
    strictKeys(node, Set.of("category", "budget", "condition", "requirements", "clarification"));
    return out;
  }
}
