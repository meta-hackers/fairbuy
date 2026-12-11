package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class DiscoveryRound {
  public String id;
  public int number;
  public int attempt;
  public String trigger;
  public String status;
  public String createdAt;
  public String startedAt;
  public String finishedAt;
  public Long durationMs;
  public List<Product> products = new ArrayList<>();
  public List<SourceInfo> sources = new ArrayList<>();
  public String summary;
  public String error;
  public DiscoveryContext context;
  public ComparisonResult ranking;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public List<DiscoveryActivity> activities;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public List<DroppedOffer> dropped;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public List<MissingExplanation> missingQuestions;
}
