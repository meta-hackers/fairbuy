package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Offer {
  public int schemaVersion = 1;
  public String id;
  public String category;
  public String mode;
  public String provenanceUrl;
  public String fetchedAt;
  public String availability;
  public String title;
  public String seller;
  public Field<String> condition;
  public FinalPrice price;
  public Map<String, Field<AttrValue>> attributes = new LinkedHashMap<>();
  public List<String> missing = new ArrayList<>();
  public List<Evidence> evidence = new ArrayList<>();
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public SellerMarket sellerMarket;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public String priceSource;
}
