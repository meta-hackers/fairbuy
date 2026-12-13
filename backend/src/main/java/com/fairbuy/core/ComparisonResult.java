package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ComparisonResult {
  public String rankingVersion;
  public List<RankedOffer> ranked = new ArrayList<>();
  public List<Excluded> excluded = new ArrayList<>();
  public List<String> warnings = new ArrayList<>();

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Excluded {
    public String offerId;
    public List<String> reasons;
    public Excluded() {}
    public Excluded(String offerId, List<String> reasons) { this.offerId = offerId; this.reasons = reasons; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class ConstraintResult {
    public Constraint constraint;
    public String outcome;
    public String reason;
    public ConstraintResult() {}
    public ConstraintResult(Constraint constraint, String outcome, String reason) {
      this.constraint = constraint; this.outcome = outcome; this.reason = reason;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Components {
    public double cost;
    public double suitability;
    public double reliability;
    public Components() {}
    public Components(double cost, double suitability, double reliability) {
      this.cost = cost; this.suitability = suitability; this.reliability = reliability;
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class RankedOffer {
    public String offerId;
    public int rank;
    public String status;
    public double score;
    public RankedPrice price;
    public List<ConstraintResult> constraints;
    public Components breakdown;
    public Components weights;
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class RankedPrice {
    public Long cents;
    public boolean known;
    public RankedPrice() {}
    // Setter accessor for Jackson (GraalVM boolean field-setter bug, oracle/graal#12596).
    public void setKnown(boolean known) { this.known = known; }
    public RankedPrice(Long cents, boolean known) { this.cents = cents; this.known = known; }
  }
}
