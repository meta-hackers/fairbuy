package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.ArrayList;
import java.util.List;

@JsonIgnoreProperties(ignoreUnknown = true)
public class Feedback {
  public String id;
  public String productId;
  public String productName;
  public String reason;
  public String at;
  public List<Requirement> learned = new ArrayList<>();
}
