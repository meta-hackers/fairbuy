package com.fairbuy.images;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import com.fairbuy.config.Logger;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Product;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.images.ImageProxyService.PublicImage;

/** Photo recovery for owned products — port of backend/src/product-image-resolver.ts. */
public class ProductImageResolver {
  private record Selection(String url, long expiresAt) {}

  private final ProductImages productImages;
  private final ImageProxyService imageProxy;
  private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "fairbuy-image-recovery");
    t.setDaemon(true);
    return t;
  });
  private final Map<String, Selection> selections = new LinkedHashMap<>();
  private final Map<String, CompletableFuture<PublicImage>> pending = new ConcurrentHashMap<>();

  public ProductImageResolver(ProductImages productImages, ImageProxyService imageProxy) {
    this.productImages = productImages;
    this.imageProxy = imageProxy;
  }

  public ProductImageResolver() {
    this.imageProxy = new ImageProxyService(new PinnedHttpFetcher());
    this.productImages = new ProductImages(new PinnedHttpFetcher(), this.imageProxy);
  }

  private static String keyOf(Product product) {
    var offers = product.offers.stream().map(o -> java.util.List.of(o.mode, o.provenanceUrl)).toList();
    return JsonUtils.write(java.util.List.of(product.id, product.imageUrl, offers));
  }

  public PublicImage get(Product product) {
    String key = keyOf(product);
    CompletableFuture<PublicImage> existing = pending.get(key);
    if (existing != null) {
      DiagnosticStore.record("image.recovery.shared", "info", Map.of());
      return existing.join();
    }
    if (pending.size() >= 32) {
      DiagnosticStore.record("image.product.resolved", "warn",
          Logger.fields("available", false, "reason", "capacity"));
      return null;
    }
    CompletableFuture<PublicImage> future = new CompletableFuture<>();
    CompletableFuture<PublicImage> raced = pending.putIfAbsent(key, future);
    if (raced != null) return raced.join();
    executor.submit(() -> {
      try {
        future.complete(resolve(key, product));
      } catch (RuntimeException e) {
        future.completeExceptionally(e);
      } finally {
        pending.remove(key);
      }
    });
    return future.join();
  }

  private PublicImage resolve(String key, Product product) {
    long deadline = System.currentTimeMillis() + 20_000;
    Supplier<Boolean> cancelled = () -> System.currentTimeMillis() > deadline;
    String firstOfferUrl = product.offers.isEmpty() ? null : product.offers.get(0).provenanceUrl;
    Selection cached;
    synchronized (selections) { cached = selections.get(key); }
    if (cached != null && cached.expiresAt() > System.currentTimeMillis()) {
      if (cached.url() == null) {
        DiagnosticStore.record("image.product.resolved", "warn",
            Logger.fields("available", false, "cached", true));
        return null;
      }
      PublicImage image = imageProxy.getPublicImage(cached.url(), cancelled, firstOfferUrl);
      if (image != null) {
        DiagnosticStore.record("image.product.resolved", "info",
            Logger.fields("available", true, "cached", true));
        return image;
      }
    }
    long started = System.currentTimeMillis();
    String url = productImages.findSellerImage(product, product.imageUrl, cancelled);
    synchronized (selections) {
      selections.remove(key);
      selections.put(key, new Selection(url, System.currentTimeMillis() + (url != null ? 3_600_000L : 60_000L)));
      while (selections.size() > 512) {
        var it = selections.keySet().iterator();
        if (!it.hasNext()) break;
        selections.remove(it.next());
      }
    }
    Logger.info("image.product.resolved", Logger.fields("productId", product.id, "available", url != null,
        "offers", product.offers.size(), "durationMs", System.currentTimeMillis() - started));
    DiagnosticStore.record("image.product.resolved", url != null ? "info" : "warn",
        Logger.fields("available", url != null, "offers", product.offers.size(),
            "durationMs", (int) (System.currentTimeMillis() - started)));
    return url != null ? imageProxy.getPublicImage(url, cancelled, firstOfferUrl) : null;
  }
}
