package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ShoppingConfig {
  public String category;
  public String purpose;
  public Double budgetMin;
  public Double budgetMax;
  public boolean budgetHard;
  public String currency = "EUR";
  public String country;
  public String city;
  public List<Requirement> requirements = new ArrayList<>();

  public static ShoppingConfig empty() {
    ShoppingConfig c = new ShoppingConfig();
    c.currency = "EUR";
    return c;
  }
}
