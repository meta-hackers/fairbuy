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
    startup.put("ask", Map.of("model", config.askModel(), "effort", config.askReasoningEffort()));
    startup.put("configure", Map.of("model", config.configureModel(), "effort", config.configureReasoningEffort()));
    startup.put("learn", Map.of("model", config.configureModel(), "effort", config.configureReasoningEffort()));
    Map<String, Object> discovery = new LinkedHashMap<>();
    discovery.put("model", config.discoveryModel());
    discovery.put("effort", config.discoveryReasoningEffort());
    discovery.put("searchProvider", config.searchProvider());
    startup.put("discovery", discovery);
    Map<String, Object> seller = new LinkedHashMap<>();
    seller.put("model", config.sellerSearchModel());
    seller.put("effort", config.sellerSearchReasoningEffort());
    seller.put("extractionEffort", "low");
    seller.put("maxOutputTokens", 8000);
    seller.put("searchProvider", config.searchProvider());
    startup.put("sellerSearch", seller);
    startup.put("extraction", Map.of("model", config.discoveryModel(), "effort", "low", "maxOutputTokens", 16000));
    startup.put("instantClassifier", Map.of("provider", config.instantClassifierProvider(), "model", config.instantClassifierModel()));
    startup.put("illustrationClassifier", Map.of("provider", config.illustrationClassifierProvider(), "model", config.illustrationClassifierModel()));
    return startup;
  }
}
