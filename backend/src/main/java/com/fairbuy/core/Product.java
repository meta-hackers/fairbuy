package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Product {
  public String id;
  public String name;
  public String summary;
  public String why;
  public List<String> tradeoffs = new ArrayList<>();
  public List<Offer> offers = new ArrayList<>();
  public String imageUrl;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public Illustration illustration;

  @JsonIgnoreProperties(ignoreUnknown = true)
  public static class Illustration {
    public String slug;
    public String model;
    public Illustration() {}
    public Illustration(String slug, String model) { this.slug = slug; this.model = model; }
  }
}
