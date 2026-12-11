package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class FinalPrice {
  public String currency;
  public Long amountCents;
  public FinalPrice() {}
  public FinalPrice(String currency, Long amountCents) { this.currency = currency; this.amountCents = amountCents; }
}
