package com.fairbuy.ai;

import java.util.function.Consumer;
import com.fairbuy.core.JsonUtils;
import tools.jackson.databind.JsonNode;

/** Emit complete object items from a top-level JSON array without accepting partial JSON. Port of json-stream.ts. */
public class JsonStreamParser {
  private final String key;
  private final Consumer<JsonNode> onItem;
  private String text = "";
  private int offset = 0;
  private int depth = 0;
  private int stringStart = 0;
  private int itemStart = -1;
  private boolean inString = false;
  private boolean escaped = false;
  private boolean arrayFound = false;
  private boolean finished = false;
  private String property = null;
  private boolean awaitingArray = false;

  public JsonStreamParser(String key, Consumer<JsonNode> onItem) {
    this.key = key;
    this.onItem = onItem;
  }

  public void feed(String delta) {
    text += delta;
    for (; offset < text.length() && !finished; offset++) {
      char c = text.charAt(offset);
      if (inString) {
        if (escaped) escaped = false;
        else if (c == '\\') escaped = true;
        else if (c == '"') {
          inString = false;
          if (depth == 1) {
            try { property = JsonUtils.MAPPER.readValue(text.substring(stringStart, offset + 1), String.class); }
            catch (Exception ignored) { }
          }
        }
        continue;
      }
      if (c == '"') { inString = true; stringStart = offset; continue; }
      if (Character.isWhitespace(c)) continue;
      if (!arrayFound && depth == 1) {
        if (c == ':' && key.equals(property)) { awaitingArray = true; continue; }
        if (c == '[' && awaitingArray) arrayFound = true;
        property = null;
        awaitingArray = false;
      }
      if (c == '{' || c == '[') {
        if (arrayFound && depth == 2 && c == '{') itemStart = offset;
        depth++;
      } else if (c == '}' || c == ']') {
        depth--;
        if (arrayFound && depth == 2 && itemStart >= 0 && c == '}') {
          JsonNode item = JsonUtils.MAPPER.readTree(text.substring(itemStart, offset + 1));
          itemStart = -1;
          onItem.accept(item);
        }
        if (arrayFound && depth == 1 && c == ']') finished = true;
      }
    }
  }
}
