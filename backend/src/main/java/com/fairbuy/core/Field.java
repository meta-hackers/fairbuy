package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;

/** Provenance-tagged field value, discriminated by `status` (mirrors the Zod discriminated union). */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "status")
@JsonSubTypes({
  @JsonSubTypes.Type(value = Field.Verified.class, name = "verified"),
  @JsonSubTypes.Type(value = Field.SellerClaim.class, name = "seller_claim"),
  @JsonSubTypes.Type(value = Field.Estimate.class, name = "estimate"),
  @JsonSubTypes.Type(value = Field.Unknown.class, name = "unknown")
})
public abstract sealed class Field<T> permits Field.Verified, Field.SellerClaim, Field.Estimate, Field.Unknown {

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class Verified<T> extends Field<T> {
    public T value;
    public List<Evidence> evidence;
    public Verified() {}
    public Verified(T value, List<Evidence> evidence) { this.value = value; this.evidence = evidence; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class SellerClaim<T> extends Field<T> {
    public T value;
    public List<Evidence> evidence;
    public SellerClaim() {}
    public SellerClaim(T value, List<Evidence> evidence) { this.value = value; this.evidence = evidence; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class Estimate<T> extends Field<T> {
    public T value;
    public String note;
    public Estimate() {}
    public Estimate(T value, String note) { this.value = value; this.note = note; }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static final class Unknown<T> extends Field<T> {
    public Unknown() {}
  }

  public String status() {
    if (this instanceof Verified) return "verified";
    if (this instanceof SellerClaim) return "seller_claim";
    if (this instanceof Estimate) return "estimate";
    return "unknown";
  }

  @SuppressWarnings("unchecked")
  public T valueOrNull() {
    if (this instanceof Verified<?> v) return (T) v.value;
    if (this instanceof SellerClaim<?> s) return (T) s.value;
    if (this instanceof Estimate<?> e) return (T) e.value;
    return null;
  }

  public boolean isUnknown() { return this instanceof Unknown; }

  public static <T> Field<T> unknown() { return new Unknown<>(); }
  public static <T> Field<T> sellerClaim(T value, List<Evidence> evidence) { return new SellerClaim<>(value, evidence); }
  public static <T> Field<T> verified(T value, List<Evidence> evidence) { return new Verified<>(value, evidence); }
}
