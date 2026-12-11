package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class DiscoveryContext {
  public String sessionId;
  public String discoverySessionId;
  public String initialRequest;
  public ShoppingConfig initialConfig;
  public ShoppingConfig config;
  public List<Product> previousProducts = new ArrayList<>();
  public List<Product> discardedProducts = new ArrayList<>();
  public List<Feedback> feedback = new ArrayList<>();
}
