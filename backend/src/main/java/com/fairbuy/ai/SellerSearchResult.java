package com.fairbuy.ai;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fairbuy.core.DroppedOffer;
import com.fairbuy.core.Offer;
import com.fairbuy.core.SourceInfo;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class SellerSearchResult {
  public List<Offer> offers = new ArrayList<>();
  public List<SourceInfo> sources = new ArrayList<>();
  public String summary = "";
  public List<DroppedOffer> dropped;

  public SellerSearchResult() {}
  public SellerSearchResult(List<Offer> offers, List<SourceInfo> sources, String summary) {
    this.offers = offers; this.sources = sources; this.summary = summary;
  }
}
