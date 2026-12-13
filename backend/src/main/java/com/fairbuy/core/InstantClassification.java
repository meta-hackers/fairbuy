package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class InstantClassification {
  public NamedValue category;
  public Budget budget;
  public Condition condition;
  public List<RequirementHint> requirements = new java.util.ArrayList<>();
  public String clarification;

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class NamedValue {
    public String value;
    public String evidence;
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Budget {
    public double amount;
    public String currency;
    public boolean hard;
    public String evidence;

    // Setter accessor for Jackson (GraalVM boolean field-setter bug, oracle/graal#12596).
    public void setHard(boolean hard) { this.hard = hard; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Condition {
    public String value;
    public String evidence;
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class RequirementHint {
    public String label;
    public boolean hard;
    public String evidence;

    // Setter accessor for Jackson (GraalVM boolean field-setter bug, oracle/graal#12596).
    public void setHard(boolean hard) { this.hard = hard; }
  }
}
