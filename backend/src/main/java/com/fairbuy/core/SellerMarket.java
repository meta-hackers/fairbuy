package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/** Where a seller sells: "global" or a list of ISO countries; basis is source_catalog or domain. */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SellerMarket {
  public Object countries; // String "global" or List<String>
  public String basis;
  public SellerMarket() {}
  public SellerMarket(Object countries, String basis) { this.countries = countries; this.basis = basis; }

  @SuppressWarnings("unchecked")
  public boolean serves(String country) {
    if ("global".equals(countries)) return true;
    if (countries instanceof List<?> list) return list.contains(country);
    return false;
  }

  @SuppressWarnings("unchecked")
  public List<String> countryList() {
    if (countries instanceof List<?> list) return (List<String>) list;
    return List.of();
  }
}
