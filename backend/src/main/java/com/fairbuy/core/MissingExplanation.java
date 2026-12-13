package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class MissingExplanation {
  public String query;
  public String cause;
  public String product;
  public String summary;
  public List<String> reasons;
  public List<String> nextSteps;
  public String searched;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public String at;
}
