package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class DroppedOffer {
  public String reason;
  public String product;
  public String seller;
  public String host;
  public DroppedOffer() {}
  public DroppedOffer(String reason, String product, String seller, String host) {
    this.reason = reason; this.product = product; this.seller = seller; this.host = host;
  }
}
