package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class AskQuestion {
  public String prompt;
  public java.util.List<Option> options;
  public boolean multiSelect;
  public boolean allowFreeText = true;

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Option {
    public String id;
    public String label;
    public Option() {}
    public Option(String id, String label) { this.id = id; this.label = label; }
  }
}
