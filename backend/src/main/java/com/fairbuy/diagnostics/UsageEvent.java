package com.fairbuy.diagnostics;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class UsageEvent {
  public String id;
  public String sessionId;
  public String roundId;
  public String phase;
  public String operation;
  public String provider;
  public String model;
  public String status;
  public Long inputTokens;
  public Long outputTokens;
  public Long cachedTokens;
  public Long reasoningTokens;
  public long durationMs;
  public Double estimatedCostUsd;
  public String createdAt;
}
