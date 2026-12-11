package com.fairbuy.core;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static java.util.Map.entry;

/** Grounding rules for instant-classifier hints — port of packages/core/src/instant-classifier.ts. */
public final class InstantGrounding {
  private InstantGrounding() {}

  static String normalize(String text) {
    return Normalizer.normalize(text, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
  }

  static Set<String> tokens(String text) {
    Set<String> out = new HashSet<>();
    Matcher m = Pattern.compile("[\\p{L}\\p{N}]+").matcher(normalize(text));
    while (m.find()) out.add(m.group());
    return out;
  }

  static boolean hasAmount(String evidence, double amount) {
    Matcher m = Pattern.compile("\\d+(?:[.,'\u2019]\\d+)*(?:[ \\u00a0]\\d{3})*").matcher(evidence);
    while (m.find()) {
      String token = m.group();
      String digits = token.replaceAll("[ '\\u00a0\u2019]", "");
      Matcher decimal = Pattern.compile("([.,])(\\d{1,2})$").matcher(digits);
      double value;
      if (decimal.find()) {
        String intPart = digits.substring(0, decimal.start()).replaceAll("[.,]", "");
        value = Double.parseDouble(intPart + "." + decimal.group(2));
      } else {
        value = Double.parseDouble(digits.replaceAll("[.,]", ""));
      }
      if (value == amount) return true;
    }
    return false;
  }

  // symbol/name markers per currency (subset identical to TS currencySymbols)
  private static final java.util.Map<String, Pattern> SYMBOLS = java.util.Map.ofEntries(
      Map.entry("EUR", Pattern.compile("\u20ac|\\beuros?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("CHF", Pattern.compile("\\bswiss francs?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("USD", Pattern.compile("us\\$|\\bus dollars?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("GBP", Pattern.compile("\u00a3|\\bpounds?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("AUD", Pattern.compile("a\\$|\\baustralian dollars?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("CAD", Pattern.compile("c(?:a)?\\$|\\bcanadian dollars?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("CNY", Pattern.compile("\\brmb\\b|\\byuan\\b|\u5143", Pattern.CASE_INSENSITIVE)),
      Map.entry("JPY", Pattern.compile("\\byen\\b|\u5186", Pattern.CASE_INSENSITIVE)),
      Map.entry("INR", Pattern.compile("\u20b9|\\brupees?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("BRL", Pattern.compile("r\\$|\\breais\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("MXN", Pattern.compile("mx\\$", Pattern.CASE_INSENSITIVE)),
      Map.entry("SGD", Pattern.compile("s\\$|\\bsingapore dollars?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("HKD", Pattern.compile("hk\\$|\\bhong kong dollars?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("NZD", Pattern.compile("nz\\$|\\bnew zealand dollars?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("PLN", Pattern.compile("z\u0142", Pattern.CASE_INSENSITIVE)),
      Map.entry("CZK", Pattern.compile("k\u010d", Pattern.CASE_INSENSITIVE)),
      Map.entry("HUF", Pattern.compile("\\bft\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("TRY", Pattern.compile("\u20ba|\\bliras?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("ILS", Pattern.compile("\u20aa|\\bshekels?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("KRW", Pattern.compile("\u20a9|\\bwon\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("THB", Pattern.compile("\u0e3f|\\bbaht\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("MYR", Pattern.compile("\\brm\\b|\\bringgit\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("IDR", Pattern.compile("\\brp\\b|\\brupiah\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("PHP", Pattern.compile("\u20b1|\\bpiso\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("VND", Pattern.compile("\u20ab|\\bdong\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("NGN", Pattern.compile("\u20a6|\\bnaira\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("UAH", Pattern.compile("\u20b4|\\bhryvnia\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("RUB", Pattern.compile("\u20bd|\\brubles?\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("KZT", Pattern.compile("\u20b8|\\btenge\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("GEL", Pattern.compile("\u20be|\\blari\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("BDT", Pattern.compile("\u09f3|\\btaka\\b", Pattern.CASE_INSENSITIVE)),
      Map.entry("TWD", Pattern.compile("nt\\$", Pattern.CASE_INSENSITIVE))
  );

  static boolean hasCurrencyMarker(String currency, String evidence) {
    if (Pattern.compile("\\b" + Pattern.quote(currency) + "\\b", Pattern.CASE_INSENSITIVE).matcher(evidence).find()) return true;
    Pattern p = SYMBOLS.get(currency);
    return p != null && p.matcher(evidence).find();
  }

  private static final java.util.Map<String, Pattern> CONDITION_MARKERS = java.util.Map.of(
      "new", Pattern.compile("\\b(new|neuf|neuve|neu|nuovo|nuova)\\b"),
      "used", Pattern.compile("\\b(used|second[ -]?hand|occasion|gebraucht|usato|usata)\\b"),
      "refurbished", Pattern.compile("\\b(refurbished|renewed|reconditionne|reconditionnee|generaluberholt|ricondizionato|ricondizionata)\\b"));

  static String collapse(String text) {
    return normalize(text).replaceAll("\\s+", " ").trim();
  }

  private static String escapeRegExp(String text) {
    StringBuilder sb = new StringBuilder();
    for (char c : text.toCharArray()) {
      if ("\\.+*?^${}()|[]".indexOf(c) >= 0) sb.append('\\');
      sb.append(c);
    }
    return sb.toString();
  }

  private static List<String> wordsOf(String text) {
    List<String> out = new ArrayList<>();
    Matcher m = Pattern.compile("[\\p{L}\\p{N}]+").matcher(normalize(text));
    while (m.find()) out.add(m.group());
    return out;
  }

  /** Validate (already parsed/typed) classification against the draft text. Caller validates shape first. */
  public static InstantClassification ground(InstantClassification parsed, String text) {
    InstantClassification out = new InstantClassification();
    String draft = collapse(text);
    java.util.function.Predicate<String> grounded = evidence -> {
      if (evidence == null) return false;
      String quote = collapse(evidence);
      if (quote.isEmpty()) return false;
      // Whole-word quote: Java lookbehind cannot express unicode letter classes easily for
      // both sides with variable patterns; use (?<![\p{L}\p{N}]) equivalent via \b on letters:
      Pattern p = Pattern.compile("(?<![\\p{L}\\p{N}])" + escapeRegExp(quote) + "(?![\\p{L}\\p{N}])", Pattern.UNICODE_CHARACTER_CLASS);
      return p.matcher(draft).find();
    };

    InstantClassification.Budget budget = null;
    if (parsed.budget != null && grounded.test(parsed.budget.evidence)
        && hasAmount(parsed.budget.evidence, parsed.budget.amount)) {
      budget = parsed.budget;
      if (budget.currency != null && !hasCurrencyMarker(budget.currency, budget.evidence)) {
        budget.currency = null;
      }
      if (budget.currency == null) {
        List<String> named = new ArrayList<>();
        for (String c : Currencies.ALL) if (hasCurrencyMarker(c, budget.evidence)) named.add(c);
        if (named.size() == 1) budget.currency = named.get(0);
      }
      if (Pattern.compile("\\b(around|about|approximately|environ|circa|ungefahr)\\b").matcher(normalize(budget.evidence)).find()) {
        budget.hard = false;
      }
    }
    out.budget = budget;

    out.category = null;
    if (parsed.category != null && grounded.test(parsed.category.evidence)) {
      Set<String> evTokens = tokens(parsed.category.evidence);
      boolean wordShared = wordsOf(parsed.category.value).stream()
          .anyMatch(w -> w.length() > 1 && evTokens.contains(w));
      if (wordShared) out.category = parsed.category;
    }

    out.condition = null;
    if (parsed.condition != null && grounded.test(parsed.condition.evidence)) {
      Pattern marker = CONDITION_MARKERS.get(parsed.condition.value);
      if (marker != null && marker.matcher(normalize(parsed.condition.evidence)).find()) {
        out.condition = parsed.condition;
      }
    }

    out.requirements = new ArrayList<>();
    if (parsed.requirements != null) {
      for (var r : parsed.requirements) {
        if (!grounded.test(r.evidence)) continue;
        Set<String> evTokens = tokens(r.evidence);
        boolean wordShared = wordsOf(r.label).stream().anyMatch(w -> w.length() > 1 && evTokens.contains(w));
        if (wordShared) out.requirements.add(r);
      }
    }
    out.clarification = parsed.clarification;
    return out;
  }
}
