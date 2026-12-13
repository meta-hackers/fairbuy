package com.fairbuy.core;

import java.io.InputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** Offline product-artwork catalog — port of packages/core/src/illustrations.ts. */
public final class Illustrations {
  private Illustrations() {}

  public record Entry(String slug, String description, List<String> aliases) {}

  private static final List<Entry> CATALOG = load();
  private static final Map<String, Boolean> SLUGS = new LinkedHashMap<>();
  private record Alias(String slug, String word) {}
  private static final List<Alias> ALIASES = buildAliases();

  static {
    for (Entry e : CATALOG) SLUGS.put(e.slug(), Boolean.TRUE);
  }

  private static List<Entry> load() {
    try (InputStream in = Illustrations.class.getResourceAsStream("/product-illustrations.json")) {
      if (in == null) return List.of(new Entry("generic", "a plain cardboard parcel", List.of("product", "item")));
      JsonNode root = JsonUtils.MAPPER.readTree(in);
      List<Entry> out = new ArrayList<>();
      for (JsonNode row : root) {
        String slug = row.get(0).asString();
        String description = row.get(1).asString();
        String words = row.size() > 2 && !row.get(2).isNull() ? row.get(2).asString() : "";
        out.add(new Entry(slug, description, words.isEmpty() ? List.of() : List.of(words.split("\\|"))));
      }
      return List.copyOf(out);
    } catch (Exception e) {
      throw new IllegalStateException("product-illustrations.json not loadable", e);
    }
  }

  private static List<Alias> buildAliases() {
    List<Alias> out = new ArrayList<>();
    for (Entry e : CATALOG) {
      if ("generic".equals(e.slug())) continue;
      for (String w : e.aliases()) out.add(new Alias(e.slug(), normalize(w)));
    }
    out.sort((a, b) -> Integer.compare(b.word().length(), a.word().length()));
    return List.copyOf(out);
  }

  public static List<Entry> catalog() { return CATALOG; }
  public static boolean isIllustrationSlug(String value) { return value != null && SLUGS.containsKey(value); }

  static String normalize(String value) {
    return Normalizer.normalize(value, Normalizer.Form.NFKD).replaceAll("\\p{M}+", "")
        .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
  }

  public static String illustrationSlug(String category, String name) {
    String text = " " + normalize((category != null ? category : "") + " " + (name != null ? name : "")) + " ";
    for (Alias a : ALIASES) {
      if (text.contains(" " + a.word() + " ")) return a.slug();
    }
    return "generic";
  }
}
