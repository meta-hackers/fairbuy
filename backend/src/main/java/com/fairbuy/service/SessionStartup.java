package com.fairbuy.service;

import java.util.LinkedHashMap;
import java.util.Map;
import com.fairbuy.config.Settings;

/** Persisted per-session startup snapshot — port of session-startup.ts. */
public final class SessionStartup {
  private SessionStartup() {}

  public static Map<String, Object> build(Settings config, String mode) {
    Map<String, Object> startup = new LinkedHashMap<>();
    startup.put("schemaVersion", 1);
    startup.put("mode", mode);
    startup.put("aiEnabled", "live".equals(mode));
    startup.put("ask", Map.of("model", config.ASK_MODEL, "effort", config.ASK_REASONING_EFFORT));
    startup.put("configure", Map.of("model", config.CONFIGURE_MODEL, "effort", config.CONFIGURE_REASONING_EFFORT));
    startup.put("learn", Map.of("model", config.CONFIGURE_MODEL, "effort", config.CONFIGURE_REASONING_EFFORT));
    Map<String, Object> discovery = new LinkedHashMap<>();
    discovery.put("model", config.DISCOVERY_MODEL);
    discovery.put("effort", config.DISCOVERY_REASONING_EFFORT);
    discovery.put("searchProvider", config.SEARCH_PROVIDER);
    startup.put("discovery", discovery);
    Map<String, Object> seller = new LinkedHashMap<>();
    seller.put("model", config.SELLER_SEARCH_MODEL);
    seller.put("effort", config.SELLER_SEARCH_REASONING_EFFORT);
    seller.put("extractionEffort", "low");
    seller.put("maxOutputTokens", 8000);
    seller.put("searchProvider", config.SEARCH_PROVIDER);
    startup.put("sellerSearch", seller);
    startup.put("extraction", Map.of("model", config.DISCOVERY_MODEL, "effort", "low", "maxOutputTokens", 16000));
    startup.put("instantClassifier", Map.of("provider", config.INSTANT_CLASSIFIER_PROVIDER, "model", config.INSTANT_CLASSIFIER_MODEL));
    startup.put("illustrationClassifier", Map.of("provider", config.ILLUSTRATION_CLASSIFIER_PROVIDER, "model", config.ILLUSTRATION_CLASSIFIER_MODEL));
    return startup;
  }
}
