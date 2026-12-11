package com.fairbuy.config;

import java.util.concurrent.Executors;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import com.fairbuy.ai.AIProvider;
import com.fairbuy.ai.DemoAIProvider;
import com.fairbuy.ai.InstantClassifier;
import com.fairbuy.ai.IllustrationClassifier;
import com.fairbuy.ai.LiveAIProvider;
import com.fairbuy.ai.MetaClient;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.UsageStore;
import com.fairbuy.images.ImageProxyService;
import com.fairbuy.images.PinnedFetcher;
import com.fairbuy.images.PinnedHttpFetcher;
import com.fairbuy.images.ProductImageResolver;
import com.fairbuy.images.ProductImages;
import com.fairbuy.service.DiscoveryWorker;
import com.fairbuy.service.LocationResolver;
import com.fairbuy.service.ShoppingService;
import com.fairbuy.service.SourceCatalogService;
import com.fairbuy.store.MemoryStore;
import com.fairbuy.store.PostgresStore;
import com.fairbuy.store.Store;
import com.fairbuy.web.AdminSessionStore;
import com.fairbuy.web.RateLimiter;
import com.fairbuy.web.ReadyState;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Spring wiring mirroring backend/src/main.ts startup order. */
@Configuration
public class AppConfig {

  @Bean
  public Settings settings(Environment env) {
    return Settings.fromEnvironment(env);
  }

  @Bean
  public ObjectMapper objectMapper() {
    // Shared tolerant mapper (also used by JsonUtils by default).
    return JsonUtils.MAPPER;
  }

  @Bean
  public ReadyState readyState() { return new ReadyState(); }

  @Bean
  public RateLimiter rateLimiter() { return new RateLimiter(); }

  @Bean(destroyMethod = "close")
  public Store store(Settings settings) {
    if (settings.hasDatabase()) {
      return new PostgresStore(settings.jdbcUrl());
    }
    if (!"demo".equals(settings.FAIRBUY_MODE)) {
      throw new IllegalStateException("Live mode requires DATABASE_URL. Use FAIRBUY_MODE=demo for an explicitly synthetic, ephemeral preview.");
    }
    return new MemoryStore();
  }

  @Bean
  public UsageStore usageStore(Store store) {
    return new UsageStore(store.jdbcTemplate());
  }

  @Bean
  public DiagnosticStore diagnosticStore(Store store) {
    return new DiagnosticStore(store.jdbcTemplate());
  }

  @Bean
  public SourceCatalogService sourceCatalogService(Settings settings, Store store) {
    return new SourceCatalogService(settings, store);
  }

  @Bean
  public PinnedFetcher pinnedFetcher() { return new PinnedHttpFetcher(); }

  @Bean
  public ImageProxyService imageProxyService(Settings settings, PinnedHttpFetcher fetcher) {
    ImageProxyService service = new ImageProxyService(fetcher);
    service.configure(settings.IMAGE_PROXY_FALLBACK);
    return service;
  }

  @Bean
  public ProductImages productImages(PinnedFetcher fetcher, ImageProxyService imageProxy) {
    return new ProductImages(fetcher, imageProxy);
  }

  @Bean
  public ProductImageResolver productImageResolver(ProductImages productImages, ImageProxyService imageProxy) {
    return new ProductImageResolver(productImages, imageProxy);
  }

  @Bean
  public AIProvider aiProvider(Settings settings, SourceCatalogService catalog, ProductImages productImages,
                               DiagnosticStore diagnostics) {
    if ("demo".equals(settings.FAIRBUY_MODE)) return new DemoAIProvider();
    return new LiveAIProvider(settings, new MetaClient(settings),
        productImages::findSellerImage, catalog, productImages::readPage, diagnostics);
  }

  @Bean
  public ShoppingService shoppingService(Store store, AIProvider ai, Settings settings,
                                         UsageStore usage, DiagnosticStore diagnostics) {
    IllustrationClassifier illustrations = new IllustrationClassifier(settings,
        java.net.http.HttpClient.newHttpClient(),
        "https://api.cloudflare.com/client/v4/accounts/%s/ai/run/%s", usage);
    return new ShoppingService(store, ai, settings.FAIRBUY_MODE, usage, settings, diagnostics, illustrations);
  }

  @Bean
  public InstantClassifier instantClassifier(Settings settings) {
    return new InstantClassifier(settings);
  }

  @Bean
  public LocationResolver locationResolver() { return new LocationResolver(); }

  @Bean
  public AdminSessionStore adminSessionStore(Store store) {
    return new AdminSessionStore(store.jdbcTemplate());
  }

  @Bean(destroyMethod = "stop")
  public DiscoveryWorker discoveryWorker(ShoppingService service, ReadyState ready) {
    return new DiscoveryWorker(service, ready::isReady);
  }

  @Bean
  public ApplicationRunner startup(Settings settings, Store store, SourceCatalogService catalog,
                                   ReadyState ready, DiscoveryWorker worker, DiagnosticStore diagnostics,
                                   Environment env) {
    return (ApplicationArguments args) -> {
      if (store instanceof PostgresStore postgres) {
        migrateWithRetry(postgres);
      }
      if (env.getProperty("fairbuy.migrate-only", Boolean.class, false)) {
        Logger.info("database.migration.complete");
        System.exit(0);
      }
      var status = catalog.load();
      if (status.error() != null) {
        Logger.warn("source_catalog.startup.load_failed", Logger.fields("error", status.error()));
      }
      ready.setReady();
      Logger.info("server.ready", Logger.fields("mode", settings.FAIRBUY_MODE, "port", settings.PORT));
      if (settings.CATALOG_SYNC_ON_START) {
        Executors.newSingleThreadExecutor(r -> {
          Thread t = new Thread(r, "fairbuy-catalog-sync");
          t.setDaemon(true);
          return t;
        }).submit(() -> {
          var synced = catalog.sync();
          if (synced.error() != null) {
            Logger.warn("source_catalog.startup.failed", Logger.fields("error", synced.error()));
          } else {
            Logger.info("source_catalog.startup.synced",
                Logger.fields("entries", synced.count(), "version", synced.version()));
          }
        });
      }
      worker.start();
    };
  }

  private void migrateWithRetry(PostgresStore store) {
    for (int attempt = 1; ; attempt++) {
      try {
        store.migrate();
        Logger.info("database.ready");
        return;
      } catch (RuntimeException e) {
        Logger.error("database.migration.retrying", Logger.fields("attempt", attempt,
            "error", e.getClass().getSimpleName()));
        if (attempt >= 12) {
          Logger.error("database.migration.failed", Logger.fields("attempts", attempt));
          throw e;
        }
        try {
          Thread.sleep(Math.min(5000L * attempt, 30000L));
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw e;
        }
      }
    }
  }

  // JsonMapper is referenced to keep the tolerant configuration visible at the wiring site.
  @SuppressWarnings("unused")
  private static final JsonMapper JSON_MAPPER = JsonMapper.builder()
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();
}
