package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class DiscoveryActivity {
  public String message;
  public String at;
  public DiscoveryActivity() {}
  public DiscoveryActivity(String message, String at) { this.message = message; this.at = at; }
}
