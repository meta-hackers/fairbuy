package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Evidence {
  public String sourceType;
  public String ref;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public String snippet;
  public String at;

  public Evidence() {}
  public Evidence(String sourceType, String ref, String snippet, String at) {
    this.sourceType = sourceType; this.ref = ref; this.snippet = snippet; this.at = at;
  }
}
