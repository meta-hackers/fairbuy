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

  // Setter present so Jackson deserializes via the method accessor: on
  // GraalVM native images its field-setter MethodHandle adaptation corrupts
  // Boolean into Integer for primitive boolean fields (oracle/graal#12596).
  // Harmless on the JVM; fields stay primitive so the wire format is unchanged.
  public void setBudgetHard(boolean budgetHard) { this.budgetHard = budgetHard; }

  public static ShoppingConfig empty() {
    ShoppingConfig c = new ShoppingConfig();
    c.currency = "EUR";
    return c;
  }
}
