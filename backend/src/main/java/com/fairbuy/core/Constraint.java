package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Constraint {
  public String attribute;
  public String op;
  public Object value;
  public boolean hard;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public String label;

  public Constraint() {}

  // Setter accessor for Jackson (GraalVM boolean field-setter bug, oracle/graal#12596).
  public void setHard(boolean hard) { this.hard = hard; }

  public Constraint(String attribute, String op, Object value, boolean hard) {
    this.attribute = attribute; this.op = op; this.value = value; this.hard = hard;
  }
  public Constraint(String attribute, String op, Object value, boolean hard, String label) {
    this.attribute = attribute; this.op = op; this.value = value; this.hard = hard; this.label = label;
  }
}
