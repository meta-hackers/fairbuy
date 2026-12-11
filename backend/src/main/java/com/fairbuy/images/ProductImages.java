package com.fairbuy.images;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fairbuy.config.Logger;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Product;
import com.fairbuy.diagnostics.DiagnosticStore;
import tools.jackson.databind.JsonNode;

/** Seller page reading and product-image extraction — port of backend/src/product-images.ts. */
public class ProductImages {
  public record Page(String html, String url) {}

  static final int MAX_PAGE_BYTES = 2 * 1024 * 1024;
  static final Duration PAGE_TIMEOUT = Duration.ofSeconds(6);
  static final int MAX_REDIRECTS = 3;
  private static final Pattern GENERIC_IMAGE = Pattern.compile(
      "(^|[/_.-])(logo|logos|sprite|sprites|favicon|placeholder|no-image|noimage|coming-soon|default-image|defaultimage|site-icon|brand-logo|mstile|apple-touch|pwa)([/_.-]|$)",
      Pattern.CASE_INSENSITIVE);

  private final PinnedFetcher fetcher;
  private final ImageProxyService imageProxy;

  public ProductImages(PinnedFetcher fetcher, ImageProxyService imageProxy) {
    this.fetcher = fetcher;
    this.imageProxy = imageProxy;
  }

  public ProductImages() { this(new PinnedHttpFetcher(), new ImageProxyService(new PinnedHttpFetcher())); }

  private record PageAttempt(int status, String location, String html) {}

  private PageAttempt requestPage(String url, Supplier<Boolean> cancelled) {
    if (cancelled != null && cancelled.get()) return new PageAttempt(0, null, null);
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8");
    headers.put("Accept-Language", "en-US,en;q=0.9");
    headers.put("User-Agent", ImageProxyService.BROWSER_USER_AGENT);
    PinnedFetcher.Response resp;
    try {
      resp = fetcher.fetch(url, headers, MAX_PAGE_BYTES, PAGE_TIMEOUT);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return new PageAttempt(0, null, null);
    }
    int status = resp.status();
    if (status >= 300 && status < 400) return new PageAttempt(status, resp.location(), null);
    String ct = resp.contentType() == null ? "" : resp.contentType();
    if (status != 200 || !ct.matches("(?i).*(text/html|application/xhtml\\+xml).*")) {
      return new PageAttempt(status, null, null);
    }
    return new PageAttempt(status, null, new String(resp.body(), StandardCharsets.UTF_8));
  }

  public Page readPage(String value, Supplier<Boolean> cancelled) {
    long started = System.currentTimeMillis();
    String url = Links.safeUrl(value);
    if (url == null) return null;
    for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
      if (cancelled != null && cancelled.get()) return null;
      PageAttempt result = requestPage(url, cancelled);
      if (result.status() >= 300 && result.status() < 400 && result.location() != null) {
        String domain = hostOf(url);
        String next;
        try { next = Links.safeUrl(URI.create(url).resolve(result.location()).toString()); }
        catch (Exception e) { next = null; }
        url = next;
        if (url == null) {
          DiagnosticStore.record("image.page.unavailable", "warn",
              Logger.fields("domain", domain, "reason", "unsafe_redirect"));
          return null;
        }
        continue;
      }
      if (result.html() == null) {
        Logger.info("image.page.unavailable", Logger.fields("host", hostOf(url), "status", result.status()));
      }
      DiagnosticStore.record(result.html() == null ? "image.page.unavailable" : "image.page.completed",
          result.html() == null ? "warn" : "info",
          Logger.fields("domain", hostOf(url), "status", result.status(),
              "durationMs", (int) (System.currentTimeMillis() - started)));
      return result.html() != null ? new Page(result.html(), url) : null;
    }
    DiagnosticStore.record("image.page.unavailable", "warn",
        Logger.fields("domain", hostOf(url), "reason", "redirect_limit"));
    return null;
  }

  private static String hostOf(String url) {
    String h = URI.create(url).getHost();
    return h == null ? "" : h;
  }

  public static String decodeHtmlEntities(String value) {
    StringBuilder out = new StringBuilder();
    Matcher m = Pattern.compile("&(?:amp|quot|apos|lt|gt|#\\d+|#x[\\da-f]+);", Pattern.CASE_INSENSITIVE).matcher(value);
    int last = 0;
    while (m.find()) {
      out.append(value, last, m.start());
      String entity = m.group().toLowerCase();
      String decoded = switch (entity) {
        case "&amp;" -> "&";
        case "&quot;" -> "\"";
        case "&apos;" -> "'";
        case "&lt;" -> "<";
        case "&gt;" -> ">";
        default -> {
          int code;
          try {
            code = entity.startsWith("&#x") ? Integer.parseInt(entity.substring(3, entity.length() - 1), 16)
                : Integer.parseInt(entity.substring(2, entity.length() - 1));
          } catch (NumberFormatException e) {
            code = -1;
          }
          yield (code > 0 && code <= 0x10ffff) ? new String(Character.toChars(code)) : "";
        }
      };
      out.append(decoded);
      last = m.end();
    }
    out.append(value.substring(last));
    return out.toString();
  }

  private static Map<String, String> attributes(String tag) {
    Map<String, String> out = new LinkedHashMap<>();
    Matcher m = Pattern.compile("([\\w:-]+)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))").matcher(tag);
    while (m.find()) {
      String v = m.group(2) != null ? m.group(2) : m.group(3) != null ? m.group(3) : m.group(4);
      out.put(m.group(1).toLowerCase(), decodeHtmlEntities(v == null ? "" : v));
    }
    return out;
  }

  private static List<String> srcsetUrls(String value) {
    List<String> out = new ArrayList<>();
    for (String part : value.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) out.add(trimmed.split("\\s+")[0]);
    }
    return out;
  }

  private static void productJsonImages(JsonNode value, List<String> output) {
    if (value == null || value.isNull()) return;
    if (value.isArray()) {
      for (JsonNode item : value) productJsonImages(item, output);
      return;
    }
    if (!value.isObject()) return;
    List<String> types = new ArrayList<>();
    JsonNode t = value.get("@type");
    if (t != null && t.isArray()) for (JsonNode x : t) types.add(x.asString());
    else if (t != null) types.add(t.asString());
    if (types.contains("Product")) {
      JsonNode image = value.get("image");
      List<JsonNode> images = new ArrayList<>();
      if (image != null && image.isArray()) for (JsonNode i : image) images.add(i);
      else if (image != null) images.add(image);
      for (JsonNode img : images) {
        String url = null;
        if (img.isString()) url = img.asString();
        else if (img.isObject()) {
          if (img.path("url").isTextual()) url = img.path("url").asString();
          else if (img.path("contentUrl").isTextual()) url = img.path("contentUrl").asString();
        }
        if (url != null) output.add(url);
      }
    }
    if (value.has("@graph")) productJsonImages(value.get("@graph"), output);
    if (value.has("mainEntity")) productJsonImages(value.get("mainEntity"), output);
  }

  public static boolean isGenericImageUrl(String value) {
    try {
      URI uri = URI.create(value);
      String path = uri.getRawPath() == null ? "" : uri.getRawPath();
      try { path = java.net.URLDecoder.decode(path, StandardCharsets.UTF_8); } catch (Exception ignored) { }
      return path.matches("(?i).*\\.svg$") || GENERIC_IMAGE.matcher(path).find();
    } catch (Exception e) {
      return true;
    }
  }

  /** Metadata grounded in seller HTML; Product JSON-LD first, generic logos skipped. */
  public static List<String> sellerImages(String html, String pageUrl) {
    List<String> candidates = new ArrayList<>();
    Matcher scripts = Pattern.compile(
        "<script\\b[^>]*type\\s*=\\s*[\"']application/ld\\+json[\"'][^>]*>([\\s\\S]*?)</script\\s*>",
        Pattern.CASE_INSENSITIVE).matcher(html);
    while (scripts.find()) {
      try {
        JsonNode parsed = JsonUtils.MAPPER.readTree(scripts.group(1));
        productJsonImages(parsed, candidates);
      } catch (Exception ignored) { }
    }
    Matcher links = Pattern.compile("<link\\b[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
    while (links.find()) {
      Map<String, String> values = attributes(links.group());
      String rel = values.getOrDefault("rel", "");
      if (Arrays.asList(rel.toLowerCase().split("\\s+")).contains("image_src") && values.get("href") != null) {
        candidates.add(values.get("href"));
      }
    }
    List<String[]> meta = new ArrayList<>();
    Matcher metas = Pattern.compile("<meta\\b[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
    while (metas.find()) {
      Map<String, String> values = attributes(metas.group());
      String key = values.get("property") != null ? values.get("property")
          : values.get("name") != null ? values.get("name") : values.get("itemprop");
      if (key != null && values.get("content") != null) meta.add(new String[]{key.toLowerCase(), values.get("content")});
    }
    for (String key : List.of("image", "og:image:secure_url", "og:image", "twitter:image", "twitter:image:src")) {
      for (String[] pair : meta) if (pair[0].equals(key)) candidates.add(pair[1]);
    }
    Matcher imgs = Pattern.compile("<img\\b[^>]*>", Pattern.CASE_INSENSITIVE).matcher(html);
    while (imgs.find()) {
      Map<String, String> values = attributes(imgs.group());
      if (!"image".equalsIgnoreCase(values.getOrDefault("itemprop", ""))) continue;
      if (values.get("content") != null) candidates.add(values.get("content"));
      String srcset = values.get("data-srcset") != null ? values.get("data-srcset") : values.get("srcset");
      if (srcset != null) {
        List<String> urls = srcsetUrls(srcset);
        java.util.Collections.reverse(urls);
        candidates.addAll(urls);
      }
      if (values.get("data-src") != null) candidates.add(values.get("data-src"));
      if (values.get("data-original") != null) candidates.add(values.get("data-original"));
      if (values.get("src") != null) candidates.add(values.get("src"));
    }
    Set<String> images = new LinkedHashSet<>();
    for (String candidate : candidates) {
      try {
        String resolved = URI.create(pageUrl).resolve(candidate).toString();
        String safe = Links.safeUrl(resolved);
        if (safe != null && safe.length() <= 2000 && !isGenericImageUrl(safe)) images.add(safe);
      } catch (Exception ignored) { }
    }
    return new ArrayList<>(images);
  }

  public static String sellerImage(String html, String pageUrl) {
    List<String> images = sellerImages(html, pageUrl);
    return images.isEmpty() ? null : images.get(0);
  }

  public static boolean imageMentionedInHtml(String html, String value) {
    return decodeHtmlEntities(html).contains(value);
  }

  /** Validate the preferred image, then seller-page metadata candidates, up to 20s total. */
  public String findSellerImage(Product product, String preferredImage, Supplier<Boolean> cancelled) {
    long deadline = System.currentTimeMillis() + 20_000;
    Supplier<Boolean> bound = () -> (cancelled != null && cancelled.get()) || System.currentTimeMillis() > deadline;
    List<com.fairbuy.core.Offer> offers = product.offers.stream().filter(o -> "live".equals(o.mode)).toList();
    Set<String> checked = new LinkedHashSet<>();
    java.util.function.BiPredicate<String, String> usable = (url, referer) -> {
      String key = url + "\u0000" + referer;
      if (checked.contains(key) || isGenericImageUrl(url) || bound.get()) return false;
      checked.add(key);
      return imageProxy.getPublicImage(url, bound, referer) != null;
    };
    if (preferredImage != null && usable.test(preferredImage,
        offers.isEmpty() ? null : offers.get(0).provenanceUrl)) {
      return preferredImage;
    }
    for (var offer : offers) {
      if (bound.get()) return null;
      String source = offer.provenanceUrl;
      if (source == null || source.isEmpty()) continue;
      Page page = readPage(source, bound);
      if (page == null) continue;
      List<String> candidates = sellerImages(page.html(), page.url()).subList(
          0, Math.min(6, sellerImages(page.html(), page.url()).size()));
      if (candidates.isEmpty()) {
        Logger.info("image.page.no_candidates", Logger.fields("host", hostOf(page.url())));
        DiagnosticStore.record("image.page.no_candidates", "warn", Logger.fields("domain", hostOf(page.url())));
      }
      for (String image : candidates) {
        // usable as lambda can't capture loop-mutated checked effectively via BiPredicate with bound supplier thread - same thread ok
        String key = image + "\u0000" + page.url();
        if (checked.contains(key) || isGenericImageUrl(image) || bound.get()) continue;
        checked.add(key);
        if (imageProxy.getPublicImage(image, bound, page.url()) != null) return image;
      }
    }
    return null;
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  static class Unused { }
}
