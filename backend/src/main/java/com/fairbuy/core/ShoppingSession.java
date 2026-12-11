package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ShoppingSession {
  public String id;
  public int version;
  public String mode;
  public String createdAt;
  public String updatedAt;
  public String stage;
  public String askSessionId;
  public String configureSessionId;
  public List<ChatMessage> askMessages = new ArrayList<>();
  public List<ChatMessage> configureMessages = new ArrayList<>();
  public ShoppingConfig config;
  public ShoppingConfig initialConfig;
  public boolean ready;
  public List<String> missing = new ArrayList<>();
  public List<Feedback> feedback = new ArrayList<>();
  public List<DiscoveryRound> rounds = new ArrayList<>();
  public String selectedProductId;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public SellerSearch sellerSearch;
}
