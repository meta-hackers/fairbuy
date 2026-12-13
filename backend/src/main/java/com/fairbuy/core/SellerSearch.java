package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class SellerSearch {
  public String id;
  public String productId;
  public String productName;
  public int attempt;
  public String status;
  public String createdAt;
  public String startedAt;
  public String finishedAt;
  public Long durationMs;
  public List<Offer> offers = new ArrayList<>();
  public List<SourceInfo> sources = new ArrayList<>();
  public String summary;
  public String error;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public List<DiscoveryActivity> activities;
}
