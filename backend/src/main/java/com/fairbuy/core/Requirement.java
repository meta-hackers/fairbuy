package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/** One brief requirement. `value` is a JSON number, string, boolean or null. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class Requirement {
  public String label;
  public boolean hard;
  public String attribute;
  public String op;
  public Object value;
  public String unit;

  public Requirement() {}
  public Requirement(String label, boolean hard, String attribute, String op, Object value, String unit) {
    this.label = label; this.hard = hard; this.attribute = attribute; this.op = op; this.value = value; this.unit = unit;
  }
}
