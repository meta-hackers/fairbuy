package com.fairbuy.images;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import com.fairbuy.config.Logger;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.DiagnosticEvent;

/**
 * Same-origin public image fetching — port of backend/src/image-proxy.ts.
 * Validated public HTTPS targets only, pinned DNS, bounded redirects/size,
 * raster signature checks, 24h/32MiB byte cache, wsrv.nl fallback on HTTP 403.
 */
public class ImageProxyService {
  public record PublicImage(byte[] body, String contentType) {}

  static final Set<String> ALLOWED_IMAGE_TYPES = Set.of(
      "image/jpeg", "image/jpg", "image/png", "image/webp", "image/gif", "image/avif");
  static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
  static final int MAX_REDIRECTS = 4;
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
  static final long CACHE_TTL_MS = 24L * 60 * 60 * 1000;
  static final int CACHE_MAX_BYTES = 32 * 1024 * 1024;
  static final String BROWSER_USER_AGENT =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

  private record CacheEntry(PublicImage image, long expiresAt) {}
  private record InFlight(CompletableFuture<PublicImage> promise, String traceId) {}

  private final PinnedFetcher fetcher;
  private String fallback = "wsrv";
  private final Map<String, CacheEntry> cache = new LinkedHashMap<>(16, 0.75f, true);
  private int cacheBytes = 0;
  private final Map<String, InFlight> inFlight = new HashMap<>();

  public ImageProxyService() { this(new PinnedHttpFetcher()); }
  public ImageProxyService(PinnedFetcher fetcher) { this.fetcher = fetcher; }

  public void configure(String value) {
    synchronized (this) {
      if (!fallback.equals(value)) clearCacheLocked();
      fallback = value;
    }
  }

  public synchronized void clearPublicImageCache() { clearCacheLocked(); }

  private void clearCacheLocked() {
    cache.clear();
    cacheBytes = 0;
  }

  private static boolean isImageProxy(String url) {
    String host = URI.create(url).getHost();
    return host != null && (host.equals("wsrv.nl") || host.endsWith(".wsrv.nl")
        || host.equals("weserv.nl") || host.endsWith(".weserv.nl"));
  }

  private static String hostOf(String url) {
    String h = URI.create(url).getHost();
    return h == null ? "" : h;
  }

  private static boolean isRasterImage(byte[] body, String contentType) {
    return switch (contentType) {
      case "image/jpeg", "image/jpg" -> body.length >= 3
          && (body[0] & 0xff) == 0xff && (body[1] & 0xff) == 0xd8 && (body[2] & 0xff) == 0xff;
      case "image/png" -> body.length >= 8
          && (body[0] & 0xff) == 137 && (body[1] & 0xff) == 80 && (body[2] & 0xff) == 78 && (body[3] & 0xff) == 71
          && (body[4] & 0xff) == 13 && (body[5] & 0xff) == 10 && (body[6] & 0xff) == 26 && (body[7] & 0xff) == 10;
      case "image/gif" -> body.length >= 6 && new String(body, 0, 6, StandardCharsets.US_ASCII).matches("GIF8[79]a");
      case "image/webp" -> body.length >= 12
          && "RIFF".equals(new String(body, 0, 4, StandardCharsets.US_ASCII))
          && "WEBP".equals(new String(body, 8, 4, StandardCharsets.US_ASCII));
      case "image/avif" -> body.length >= 12
          && "ftyp".equals(new String(body, 4, 4, StandardCharsets.US_ASCII))
          && new String(body, 8, Math.min(8, body.length - 8), StandardCharsets.US_ASCII).matches("(?s).*(avif|avis).*");
      default -> false;
    };
  }

  private record Attempt(int status, String location, PublicImage image, String reason) {}

  private Attempt requestImage(String url, Supplier<Boolean> cancelled, String referer) {
    if (cancelled != null && cancelled.get()) return new Attempt(0, null, null, null);
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8");
    headers.put("Accept-Language", "en-US,en;q=0.9");
    headers.put("User-Agent", BROWSER_USER_AGENT);
    if (referer != null && Links.safeUrl(referer) != null) {
      headers.put("Referer", URI.create(referer).getScheme() + "://" + URI.create(referer).getHost() + "/");
    }
    PinnedFetcher.Response resp;
    try {
      resp = fetcher.fetch(url, headers, MAX_IMAGE_BYTES, REQUEST_TIMEOUT);
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return new Attempt(0, null, null, "network_or_timeout");
    }
    int status = resp.status();
    if (status >= 300 && status < 400) return new Attempt(status, resp.location(), null, null);
    String contentType = resp.contentType() == null ? "" : resp.contentType().split(";")[0].trim().toLowerCase();
    long responseLength = resp.contentLength();
    if (status != 200 || !ALLOWED_IMAGE_TYPES.contains(contentType) || responseLength > MAX_IMAGE_BYTES || resp.tooLarge()) {
      String reason = status != 200 ? "http_status" : (responseLength > MAX_IMAGE_BYTES || resp.tooLarge()) ? "too_large" : "content_type";
      return new Attempt(status, null, null, reason);
    }
    byte[] body = resp.body();
    if (isRasterImage(body, contentType)) return new Attempt(status, null, new PublicImage(body, contentType), null);
    return new Attempt(status, null, null, "invalid_image");
  }

  public PublicImage fetchPublicImage(String value, Supplier<Boolean> cancelled, String referer) {
    return fetchImage(value, cancelled, referer, "wsrv".equals(fallback));
  }

  private PublicImage fetchImage(String value, Supplier<Boolean> cancelled, String referer, boolean allowFallback) {
    long started = System.currentTimeMillis();
    String url = Links.safeUrl(value);
    if (url == null) return null;
    for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
      if (cancelled != null && cancelled.get()) return null;
      Attempt response = requestImage(url, cancelled, referer);
      if (response.status() >= 300 && response.status() < 400 && response.location() != null) {
        String domain = hostOf(url);
        String next;
        try {
          next = Links.safeUrl(URI.create(url).resolve(response.location()).toString());
        } catch (Exception e) {
          next = null;
        }
        url = next;
        if (url == null) {
          DiagnosticStore.record("image.fetch.unavailable", "warn",
              Logger.fields("domain", domain, "reason", "unsafe_redirect"));
          return null;
        }
        continue;
      }
      if (response.image() == null) {
        Logger.info("image.fetch.unavailable", Logger.fields("host", hostOf(url),
            "status", response.status(), "reason", response.reason() != null ? response.reason() : "network_or_timeout"));
      }
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("domain", hostOf(url));
      fields.put("status", response.status());
      fields.put("durationMs", (int) (System.currentTimeMillis() - started));
      if (response.image() == null) fields.put("reason", response.reason() != null ? response.reason() : "network_or_timeout");
      DiagnosticStore.record(response.image() != null ? "image.fetch.completed" : "image.fetch.unavailable",
          response.image() != null ? "info" : "warn", fields);
      if (response.image() == null && response.status() == 403 && allowFallback
          && !(cancelled != null && cancelled.get())
          && !isImageProxy(value) && !isImageProxy(url)) {
        String proxy = "https://wsrv.nl/?url=" + java.net.URLEncoder.encode(url, StandardCharsets.UTF_8)
            + "&w=600&output=webp";
        DiagnosticStore.record("image.fallback.started", "info", Logger.fields("domain", "wsrv.nl"));
        return fetchImage(proxy, cancelled, null, false);
      }
      return response.image() != null && response.image().body().length > 0 ? response.image() : null;
    }
    DiagnosticStore.record("image.fetch.unavailable", "warn",
        Logger.fields("domain", hostOf(url), "reason", "redirect_limit"));
    return null;
  }

  public PublicImage getPublicImage(String value, Supplier<Boolean> cancelled, String referer) {
    String url = Links.safeUrl(value);
    if (url == null) return null;
    synchronized (this) {
      PublicImage cached = readCacheLocked(url);
      if (cached != null) {
        DiagnosticStore.record("image.fetch.completed", "info",
            Logger.fields("domain", hostOf(url), "cached", true));
        return cached;
      }
    }
    // Only share non-cancellable requests (one caller's deadline must not cancel another's).
    String key = url + "\u0000" + referer;
    CompletableFuture<PublicImage> sharedFuture = null;
    boolean owner = false;
    if (cancelled == null) {
      synchronized (this) {
        InFlight shared = inFlight.get(key);
        if (shared != null) {
          Map<String, Object> fields = new LinkedHashMap<>();
          if (shared.traceId() != null) fields.put("relatedTraceId", shared.traceId());
          DiagnosticStore.record("image.fetch.shared", "info", fields);
          sharedFuture = shared.promise();
        } else {
          sharedFuture = new CompletableFuture<>();
          inFlight.put(key, new InFlight(sharedFuture, DiagnosticStore.currentTraceId()));
          owner = true;
        }
      }
    }
    try {
      PublicImage image;
      if (sharedFuture != null && !owner) {
        image = sharedFuture.join();
      } else {
        image = fetchPublicImage(url, cancelled, referer);
        if (image != null) {
          synchronized (this) { writeCacheLocked(url, image); }
        }
        if (sharedFuture != null) sharedFuture.complete(image);
      }
      return image;
    } catch (RuntimeException e) {
      if (sharedFuture != null && owner) sharedFuture.complete(null);
      throw e;
    } finally {
      if (owner) {
        synchronized (this) { inFlight.remove(key); }
      }
    }
  }

  private PublicImage readCacheLocked(String url) {
    CacheEntry entry = cache.get(url);
    if (entry == null) return null;
    if (entry.expiresAt() <= System.currentTimeMillis()) {
      cache.remove(url);
      cacheBytes -= entry.image().body().length;
      return null;
    }
    return entry.image();
  }

  private void writeCacheLocked(String url, PublicImage image) {
    CacheEntry previous = cache.put(url, new CacheEntry(image, System.currentTimeMillis() + CACHE_TTL_MS));
    if (previous != null) cacheBytes -= previous.image().body().length;
    cacheBytes += image.body().length;
    var it = cache.entrySet().iterator();
    while (cacheBytes > CACHE_MAX_BYTES && it.hasNext()) {
      var eldest = it.next();
      it.remove();
      cacheBytes -= eldest.getValue().image().body().length;
    }
  }

  /** Test hook: number of cached entries. */
  public synchronized int cacheSize() { return cache.size(); }
}
