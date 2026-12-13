package com.fairbuy.diagnostics;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.LinkedHashMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class DiagnosticEvent {
  public String id;
  public String traceId;
  public String source;
  public String sessionId;
  public String roundId;
  public String productId;
  public String level;
  public String event;
  public Map<String, Object> details = new LinkedHashMap<>();
  public String createdAt;

  public DiagnosticEvent() {}

  public static class Scope {
    public String traceId;
    public String source;
    public String sessionId;
    public String roundId;
    public String productId;
    public Scope() {}
    public Scope(String traceId, String source, String sessionId, String roundId, String productId) {
      this.traceId = traceId; this.source = source; this.sessionId = sessionId;
      this.roundId = roundId; this.productId = productId;
    }
  }
}
