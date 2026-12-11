package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ShoppingLocation {
  public String country;
  public String city;
  public String currency;
  public ShoppingLocation() {}
  public ShoppingLocation(String country, String city, String currency) {
    this.country = country; this.city = city; this.currency = currency;
  }
}
