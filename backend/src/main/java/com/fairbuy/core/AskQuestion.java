package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class AskQuestion {
  public String prompt;
  public java.util.List<Option> options;
  public boolean multiSelect;
  public boolean allowFreeText = true;

  // Setter accessors for Jackson (GraalVM boolean field-setter bug, oracle/graal#12596).
  public void setMultiSelect(boolean multiSelect) { this.multiSelect = multiSelect; }
  public void setAllowFreeText(boolean allowFreeText) { this.allowFreeText = allowFreeText; }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Option {
    public String id;
    public String label;
    public Option() {}
    public Option(String id, String label) { this.id = id; this.label = label; }
  }
}
