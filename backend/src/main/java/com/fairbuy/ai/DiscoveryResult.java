package com.fairbuy.ai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fairbuy.core.DroppedOffer;
import com.fairbuy.core.Product;
import com.fairbuy.core.SourceInfo;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class DiscoveryResult {
  public List<Product> products = new ArrayList<>();
  public List<SourceInfo> sources = new ArrayList<>();
  public String summary = "";
  public List<DroppedOffer> dropped;

  public DiscoveryResult() {}
  public DiscoveryResult(List<Product> products, List<SourceInfo> sources, String summary) {
    this.products = products; this.sources = sources; this.summary = summary;
  }
}
