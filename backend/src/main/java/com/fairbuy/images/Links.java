package com.fairbuy.images;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** URL validation — port of backend/src/links.ts. */
public final class Links {
  private Links() {}

  /** Validated, normalized public HTTPS URL, or null. Fragment stripped, host lowercased. */
  public static String safeUrl(String value) {
    if (value == null) return null;
    URI uri;
    try { uri = URI.create(value.trim()); } catch (Exception e) { return null; }
    if (!"https".equalsIgnoreCase(uri.getScheme())) return null;
    if (uri.getRawUserInfo() != null) return null;
    String host = uri.getHost();
    if (host == null) return null;
    host = host.toLowerCase(java.util.Locale.ROOT).replaceAll("\\.$", "");
    int port = uri.getPort();
    if (port != -1 && port != 443) return null;
    if (!host.contains(".")) return null;
    if (isIp(host)) return null;
    if (host.startsWith("[")) return null;
    if (Pattern.compile("(^|\\.)(localhost|local|localdomain|lan|home|internal|test|invalid|example)$").matcher(host).find()) return null;
    if (host.equals("example.com") || host.endsWith(".example.com")) return null;
    // Rebuild normalized: scheme://host[:443 omitted]/path?query (fragment dropped)
    String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    StringBuilder sb = new StringBuilder("https://").append(host).append(path);
    if (uri.getRawQuery() != null) sb.append("?").append(uri.getRawQuery());
    return sb.toString();
  }

  static boolean isIp(String host) {
    if (host.matches("^(\\d{1,3}\\.){3}\\d{1,3}$")) return true;
    return host.contains(":");
  }

  private static final Set<String> SECOND_LEVEL = Set.of(
      "co.uk", "org.uk", "ac.uk", "com.au", "net.au", "org.au", "co.nz", "co.jp",
      "com.br", "com.mx", "co.in", "com.sg", "co.za", "com.tr");

  public static String siteKey(String hostname) {
    String[] labels = hostname.toLowerCase(java.util.Locale.ROOT).replaceAll("\\.$", "").split("\\.");
    List<String> parts = new java.util.ArrayList<>();
    for (String l : labels) if (!l.isEmpty()) parts.add(l);
    if (parts.size() <= 2) return String.join(".", parts);
    String tail = parts.get(parts.size() - 2) + "." + parts.get(parts.size() - 1);
    if (SECOND_LEVEL.contains(tail)) {
      return parts.get(parts.size() - 3) + "." + tail;
    }
    return tail;
  }

  private static final List<String> IMAGE_CDNS = List.of(
      "cdn-apple.com", "mzstatic.com",
      "media-amazon.com", "ssl-images-amazon.com", "images-amazon.com",
      "ebayimg.com", "ebaystatic.com",
      "contentstack.com", "ctfassets.net", "cloudinary.com", "imgix.net",
      "shopifycdn.com", "bigcommerce.com", "scene7.com", "demandware.net",
      "akamaized.net", "akamaihd.net", "cloudfront.net", "fastly.net",
      "alicdn.com", "pinimg.com", "twimg.com",
      "vinted.net", "zalando.net", "zalando.it", "zalando.de", "zalando.co.uk",
      "galaxus.com",
      "search.brave.com");

  static boolean isImageCdn(String hostname) {
    String host = hostname.toLowerCase(java.util.Locale.ROOT).replaceAll("\\.$", "");
    for (String cdn : IMAGE_CDNS) if (host.equals(cdn) || host.endsWith("." + cdn)) return true;
    return false;
  }

  /** Accept public HTTPS images hosted on the same site as a source or a known image CDN. */
  public static String safeImageUrl(String value, List<String> sourceUrls) {
    String image = value != null ? safeUrl(value) : null;
    if (image == null) return null;
    String host = URI.create(image).getHost();
    if (host == null) return null;
    for (String source : sourceUrls) {
      String s = safeUrl(source);
      if (s == null) continue;
      String sourceHost = URI.create(s).getHost();
      if (sourceHost != null && siteKey(sourceHost).equals(siteKey(host))) return image;
    }
    return isImageCdn(host) ? image : null;
  }
}
