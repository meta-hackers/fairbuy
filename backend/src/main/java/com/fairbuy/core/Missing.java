package com.fairbuy.core;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** "Why isn't this product here?" — port of packages/core/src/missing.ts. Stored data only, no model. */
public final class Missing {
  private Missing() {}

  private static final Set<String> STOPWORDS = Set.of(
      "the", "a", "an", "for", "of", "with", "and", "or", "il", "lo", "la", "un", "una", "di", "da", "per", "con",
      "der", "die", "das", "ein", "eine", "le", "les", "des", "du", "el", "los", "las", "de", "y");

  static List<String> words(String text) {
    String n = Normalizer.normalize(text, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
    List<String> out = new ArrayList<>();
    var m = Pattern.compile("[\\p{L}\\p{N}]+").matcher(n);
    while (m.find()) {
      String w = m.group();
      if (w.length() > 1 && !STOPWORDS.contains(w)) out.add(w);
    }
    return out;
  }

  private static String digits(String text) { return text.replaceAll("\\D", ""); }

  public static boolean mentionsProduct(String query, String text) {
    List<String> wanted = words(query);
    if (wanted.isEmpty()) return false;
    String reference = digits(query);
    if (reference.length() >= 5 && digits(text).contains(reference)) return true;
    Set<String> have = new HashSet<>(words(text));
    long found = wanted.stream().filter(have::contains).count();
    return found >= Math.min(2, wanted.size()) && (double) found / wanted.size() >= 0.6;
  }

  private static List<String> stepsForExclusion(List<String> reasons) {
    Set<String> steps = new LinkedHashSet<>();
    for (String reason : reasons) {
      if (Pattern.compile("budget", Pattern.CASE_INSENSITIVE).matcher(reason).find()) {
        steps.add("Raise the budget or make it flexible in Configure.");
      } else if (reason.contains("Different currency")) {
        steps.add("Switch the currency in Configure to the one this seller uses.");
      } else if (Pattern.compile("^Seller serves").matcher(reason).find()) {
        steps.add("Check the shopping country in Configure: sellers that only serve other countries are excluded.");
      } else if (Pattern.compile("Sold out").matcher(reason).find()) {
        steps.add("Refresh the search later: it may be back in stock.");
      } else if (reason.contains("is excluded by your requirements")) {
        steps.add("Remove the brand exclusion in Configure.");
      } else {
        steps.add("Turn the failing must-have into a preference in Configure.");
      }
    }
    return new ArrayList<>(steps);
  }

  private record Answer(String cause, String product, String summary, List<String> reasons,
                        List<String> nextSteps, String searched) {}

  public static MissingExplanation explainMissing(ShoppingSession session, String query) {
    DiscoveryRound round = Shopping.latestRound(session);
    // helper mirrors TS closure
    if (round == null) {
      return toExplanation(query, new Answer("unknown", null,
          "No search has run yet, so there is nothing to check.", List.of(),
          List.of("Start a search from Configure."), ""));
    }
    ShoppingConfig config = Shopping.effectiveConfig(round.context);
    int pages = round.sources.size();
    boolean demo = round.products.stream().anyMatch(p -> p.offers.stream().anyMatch(o -> "fixture".equals(o.mode)));
    String budget;
    if (config.budgetMin != null) {
      budget = ", " + (config.budgetHard ? "price range" : "preferred price range") + " " + formatBudgetNumber(config.budgetMin)
          + (config.budgetMax != null ? " \u2013 " + formatBudgetNumber(config.budgetMax) : " and above");
    } else if (config.budgetMax != null) {
      budget = ", budget " + (config.budgetHard ? "up to" : "around") + " " + formatBudgetNumber(config.budgetMax);
    } else budget = "";
    String searched = (demo ? "Checked the synthetic demo catalog"
        : "Searched " + pages + " " + (pages == 1 ? "page" : "pages"))
        + " for " + (config.category != null ? config.category : "products")
        + (config.country != null ? " in " + config.country : "")
        + ", prices in " + config.currency + budget + ".";

    if ("queued".equals(round.status) || "running".equals(round.status)) {
      return toExplanation(query, new Answer("unknown", null,
          "The search is still running. Ask again when it finishes.", List.of(), List.of(), searched));
    }

    Set<String> ranked = new HashSet<>();
    if (round.ranking != null) for (var r : round.ranking.ranked) ranked.add(r.offerId);

    for (Product p : Shopping.activeProducts(session)) {
      if (mentionsProduct(query, p.name) && p.offers.stream().anyMatch(o -> ranked.contains(o.id))) {
        return toExplanation(query, new Answer("shown", p.name, p.name + " is among your current results.",
            List.of(), List.of(), searched));
      }
    }

    // discarded
    String removedName = null;
    String removedReason = "";
    for (Feedback f : session.feedback) {
      if (f.productName != null && mentionsProduct(query, f.productName)) { removedName = f.productName; removedReason = f.reason; break; }
    }
    if (removedName == null) {
      for (Product p : round.context.discardedProducts) {
        if (mentionsProduct(query, p.name)) { removedName = p.name; break; }
      }
    }
    if (removedName != null) {
      List<String> reasons = removedReason != null && !removedReason.isEmpty()
          ? List.of("Your feedback: \u201c" + removedReason + "\u201d") : List.of();
      return toExplanation(query, new Answer("discarded", removedName,
          "You removed " + removedName + " earlier with feedback.", reasons,
          List.of("Undo that feedback in \u201cWhat we\u2019ve learned\u201d to bring it back."), searched));
    }

    for (Product p : round.products) {
      if (mentionsProduct(query, p.name)) {
        Set<String> reasonSet = new LinkedHashSet<>();
        if (round.ranking != null) {
          for (var e : round.ranking.excluded) {
            if (p.offers.stream().anyMatch(o -> o.id.equals(e.offerId))) reasonSet.addAll(e.reasons);
          }
        }
        List<String> reasons = new ArrayList<>(reasonSet);
        return toExplanation(query, new Answer("excluded", p.name,
            p.name + " was found, but every offer for it was ruled out by your brief.",
            reasons, stepsForExclusion(reasons), searched));
      }
    }

    List<DroppedOffer> dropped = new ArrayList<>();
    if (round.dropped != null) for (DroppedOffer d : round.dropped) if (mentionsProduct(query, d.product)) dropped.add(d);
    if (!dropped.isEmpty()) {
      Set<String> reasonSet = new LinkedHashSet<>();
      for (DroppedOffer d : dropped) {
        String who = d.seller != null ? d.seller : d.host != null ? d.host : "An offer";
        reasonSet.add(who + ": " + Shopping.DROP_REASONS.getOrDefault(d.reason, d.reason));
      }
      Set<String> steps = new LinkedHashSet<>();
      for (DroppedOffer d : dropped) {
        if ("not_a_seller".equals(d.reason)) {
          steps.add("Only specification or review pages listed it. Add a seller you trust as a preference and refresh the search.");
        } else if ("previously_discarded".equals(d.reason)) {
          steps.add("Undo that feedback in \u201cWhat we\u2019ve learned\u201d to bring it back.");
        } else {
          steps.add("Refresh the search: the page it came from could not be verified this time.");
        }
      }
      return toExplanation(query, new Answer("dropped", dropped.get(0).product,
          dropped.get(0).product + " was found, but no offer for it could be verified.",
          new ArrayList<>(reasonSet), new ArrayList<>(steps), searched));
    }

    for (SourceInfo s : round.sources) {
      if (mentionsProduct(query, s.title + " " + s.url)) {
        return toExplanation(query, new Answer("mentioned", null,
            "A page mentioning it was retrieved, but no seller offer for it could be verified.",
            List.of("Retrieved page: " + s.title),
            List.of("Add the exact model name to your brief in Configure and refresh the search."), searched));
      }
    }
    if (demo) {
      return toExplanation(query, new Answer("not_retrieved", null,
          "It is not in the synthetic demo catalog.", List.of(),
          List.of("Try the live app to search the web for it."), searched));
    }
    if (pages == 0) {
      return toExplanation(query, new Answer("unknown", null,
          "This search returned no pages, so we cannot tell whether it is available for your brief.",
          List.of(), List.of("Refresh the search, or broaden the category, budget or must-haves in Configure."), searched));
    }
    return toExplanation(query, new Answer("not_retrieved", null,
        "It did not appear on any of the " + pages + " pages this search returned: it was not found, rather than rejected.",
        List.of(),
        List.of("Add the exact model name to your brief in Configure and refresh the search.",
            "If it is sold elsewhere, check the shopping country and currency."), searched));
  }

  private static String formatBudgetNumber(Double d) {
    // JS template interpolation of a number: 700 -> "700", 700.5 -> "700.5"
    if (d == null) return "null";
    return Ranking.formatNumber(d);
  }

  private static MissingExplanation toExplanation(String query, Answer a) {
    MissingExplanation e = new MissingExplanation();
    e.query = query; e.cause = a.cause(); e.product = a.product(); e.summary = a.summary();
    e.reasons = a.reasons(); e.nextSteps = a.nextSteps(); e.searched = a.searched();
    return e;
  }
}
