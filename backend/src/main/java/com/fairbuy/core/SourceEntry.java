package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class SourceEntry {
  public String domain;
  public String name;
  public List<String> roles;
  public List<String> verticals;
  public Object countries; // "global" or List<String>
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public int priority;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public String note;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public Boolean enabled;

  public boolean countryMatches(String country) {
    if ("global".equals(countries)) return true;
    if (country == null) return false;
    if (countries instanceof List<?> list) return list.contains(country);
    return false;
  }

  @SuppressWarnings("unchecked")
  public List<String> countryList() {
    if (countries instanceof List<?> list) return (List<String>) list;
    return List.of();
  }
}
