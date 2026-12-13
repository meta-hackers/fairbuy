package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;

/** Typed attribute value, discriminated by `kind`. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
  @JsonSubTypes.Type(value = AttrValue.NumberVal.class, name = "number"),
  @JsonSubTypes.Type(value = AttrValue.EnumVal.class, name = "enum"),
  @JsonSubTypes.Type(value = AttrValue.BoolVal.class, name = "bool"),
  @JsonSubTypes.Type(value = AttrValue.TextVal.class, name = "text")
})
public abstract sealed class AttrValue permits AttrValue.NumberVal, AttrValue.EnumVal, AttrValue.BoolVal, AttrValue.TextVal {

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class NumberVal extends AttrValue {
    public double value;
    public String unit;
    public NumberVal() {}
    public NumberVal(double value, String unit) { this.value = value; this.unit = unit; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class EnumVal extends AttrValue {
    public String value;
    public EnumVal() {}
    public EnumVal(String value) { this.value = value; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class BoolVal extends AttrValue {
    public boolean value;
    public BoolVal() {}
    // Setter accessor for Jackson (GraalVM boolean field-setter bug, oracle/graal#12596).
    public void setValue(boolean value) { this.value = value; }
    public BoolVal(boolean value) { this.value = value; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class TextVal extends AttrValue {
    public String value;
    public TextVal() {}
    public TextVal(String value) { this.value = value; }
  }

  public String kind() {
    if (this instanceof NumberVal) return "number";
    if (this instanceof EnumVal) return "enum";
    if (this instanceof BoolVal) return "bool";
    return "text";
  }

  /** String form used by ranking comparisons, or null for booleans. */
  public String stringValue() {
    if (this instanceof EnumVal e) return e.value;
    if (this instanceof TextVal t) return t.value;
    return null;
  }
}
