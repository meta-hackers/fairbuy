package com.fairbuy.core;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ChatMessage {
  public String role;
  public String content;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public AskQuestion question;

  public ChatMessage() {}
  public ChatMessage(String role, String content) { this.role = role; this.content = content; }
  public ChatMessage(String role, String content, AskQuestion question) {
    this.role = role; this.content = content; this.question = question;
  }
}
