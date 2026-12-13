package com.fairbuy.ai;

import com.fairbuy.core.Currencies;
import com.fairbuy.core.JsonUtils;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** JSON Schemas sent to the Meta structured-output format (mirrors backend/src/ai/schemas.ts shapes). */
public final class Schemas {
  private Schemas() {}

  private static ObjectNode obj() { return JsonUtils.MAPPER.createObjectNode(); }

  private static ObjectNode str() { ObjectNode n = obj(); n.put("type", "string"); return n; }
  private static ObjectNode num() { ObjectNode n = obj(); n.put("type", "number"); return n; }
  private static ObjectNode bool() { ObjectNode n = obj(); n.put("type", "boolean"); return n; }

  private static ObjectNode nullable(ObjectNode inner) {
    // Represent nullable as anyOf [inner, null]
    ObjectNode n = obj();
    ArrayNode any = n.putArray("anyOf");
    any.add(inner);
    ObjectNode nul = obj(); nul.put("type", "null");
    any.add(nul);
    return n;
  }

  private static ObjectNode objectSchema(ObjectNode properties) {
    ObjectNode n = obj();
    n.put("type", "object");
    n.set("properties", properties);
    return n;
  }

  private static ObjectNode currencySchema() {
    ObjectNode n = str();
    ArrayNode e = n.putArray("enum");
    for (String c : Currencies.ALL) e.add(c);
    return n;
  }

  public static ObjectNode requirement() {
    ObjectNode p = obj();
    p.set("label", str());
    p.set("hard", bool());
    p.set("attribute", nullable(str()));
    ObjectNode op = str(); op.putArray("enum").add(">=").add("<=").add("=");
    p.set("op", nullable(op));
    ObjectNode val = obj();
    ArrayNode any = val.putArray("anyOf");
    any.add(num()); any.add(str()); any.add(bool());
    ObjectNode nul = obj(); nul.put("type", "null"); any.add(nul);
    p.set("value", val);
    p.set("unit", nullable(str()));
    return objectSchema(p);
  }

  public static ObjectNode config() {
    ObjectNode p = obj();
    p.set("category", nullable(str()));
    p.set("purpose", nullable(str()));
    p.set("budgetMin", nullable(num()));
    p.set("budgetMax", nullable(num()));
    p.set("budgetHard", bool());
    p.set("currency", currencySchema());
    ObjectNode country = str(); country.put("pattern", "^[A-Z]{2}$");
    p.set("country", nullable(country));
    p.set("city", nullable(str()));
    ObjectNode reqs = obj(); reqs.put("type", "array"); reqs.set("items", requirement());
    p.set("requirements", reqs);
    return objectSchema(p);
  }

  public static ObjectNode askQuestion() {
    ObjectNode p = obj();
    p.set("prompt", str());
    ObjectNode opt = obj();
    ObjectNode optP = obj();
    optP.set("id", str()); optP.set("label", str());
    opt.put("type", "object"); opt.set("properties", optP);
    ObjectNode options = obj(); options.put("type", "array"); options.set("items", opt);
    p.set("options", options);
    p.set("multiSelect", bool());
    p.set("allowFreeText", bool());
    return objectSchema(p);
  }

  public static ObjectNode conversation() {
    ObjectNode p = obj();
    p.set("reply", str());
    p.set("config", config());
    p.set("ready", bool());
    ObjectNode missing = obj(); missing.put("type", "array"); missing.set("items", str());
    p.set("missing", missing);
    p.set("question", nullable(askQuestion()));
    return objectSchema(p);
  }

  public static ObjectNode learned() {
    ObjectNode p = obj();
    ObjectNode reqs = obj(); reqs.put("type", "array"); reqs.set("items", requirement());
    p.set("requirements", reqs);
    p.set("summary", str());
    return objectSchema(p);
  }

  public static ObjectNode extractedOffer() {
    ObjectNode p = obj();
    p.set("url", str());
    p.set("seller", str());
    p.set("price", nullable(num()));
    p.set("currency", currencySchema());
    ObjectNode avail = str(); avail.putArray("enum").add("available").add("sold_out").add("unknown");
    p.set("availability", avail);
    ObjectNode cond = str(); cond.putArray("enum").add("new").add("refurbished").add("used").add("unknown");
    p.set("condition", cond);
    p.set("quote", str());
    ObjectNode attrP = obj();
    attrP.set("key", str());
    attrP.set("text", nullable(str()));
    attrP.set("number", nullable(num()));
    attrP.set("boolean", nullable(bool()));
    attrP.set("unit", nullable(str()));
    attrP.set("quote", str());
    ObjectNode attr = obj(); attr.put("type", "object"); attr.set("properties", attrP);
    ObjectNode attrs = obj(); attrs.put("type", "array"); attrs.set("items", attr);
    p.set("attributes", attrs);
    ObjectNode missing = obj(); missing.put("type", "array"); missing.set("items", str());
    p.set("missing", missing);
    return objectSchema(p);
  }

  public static ObjectNode extraction() {
    ObjectNode p = obj();
    p.set("summary", str());
    ObjectNode prodP = obj();
    prodP.set("name", str());
    prodP.set("summary", str());
    prodP.set("why", str());
    ObjectNode tradeoffs = obj(); tradeoffs.put("type", "array"); tradeoffs.set("items", str());
    prodP.set("tradeoffs", tradeoffs);
    prodP.set("imageUrl", nullable(str()));
    ObjectNode offers = obj(); offers.put("type", "array"); offers.set("items", extractedOffer());
    prodP.set("offers", offers);
    ObjectNode product = obj(); product.put("type", "object"); product.set("properties", prodP);
    ObjectNode products = obj(); products.put("type", "array"); products.set("items", product);
    p.set("products", products);
    return objectSchema(p);
  }

  public static ObjectNode sellerExtraction() {
    ObjectNode p = obj();
    p.set("summary", str());
    ObjectNode offers = obj(); offers.put("type", "array"); offers.set("items", extractedOffer());
    p.set("offers", offers);
    return objectSchema(p);
  }

  public static ObjectNode instantClassification() {
    ObjectNode p = obj();
    ObjectNode catP = obj(); catP.set("value", str()); catP.set("evidence", str());
    ObjectNode cat = obj(); cat.put("type", "object"); cat.set("properties", catP);
    p.set("category", nullable(cat));
    ObjectNode budP = obj();
    budP.set("amount", num());
    budP.set("currency", nullable(currencySchema()));
    budP.set("hard", bool());
    budP.set("evidence", str());
    ObjectNode bud = obj(); bud.put("type", "object"); bud.set("properties", budP);
    p.set("budget", nullable(bud));
    ObjectNode condP = obj();
    ObjectNode condVal = str(); condVal.putArray("enum").add("new").add("used").add("refurbished");
    condP.set("value", condVal); condP.set("evidence", str());
    ObjectNode cond = obj(); cond.put("type", "object"); cond.set("properties", condP);
    p.set("condition", nullable(cond));
    ObjectNode reqP = obj();
    reqP.set("label", str()); reqP.set("hard", bool()); reqP.set("evidence", str());
    ObjectNode req = obj(); req.put("type", "object"); req.set("properties", reqP);
    ObjectNode reqs = obj(); reqs.put("type", "array"); reqs.set("items", req);
    p.set("requirements", reqs);
    p.set("clarification", nullable(str()));
    return objectSchema(p);
  }
}
