package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class SourceInfo {
  public String url;
  public String title;
  public SourceInfo() {}
  public SourceInfo(String url, String title) { this.url = url; this.title = title; }
}
