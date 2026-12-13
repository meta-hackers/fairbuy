package com.fairbuy.core;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Shared Jackson configuration: tolerant reads (stored snapshots may carry older fields). */
public final class JsonUtils {
  private JsonUtils() {}
  public static final ObjectMapper MAPPER = JsonMapper.builder()
      .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build();

  public static <T> T copy(T value, Class<T> type) {
    if (value == null) return null;
    return MAPPER.readValue(MAPPER.writeValueAsString(value), type);
  }

  @SuppressWarnings("unchecked")
  public static <T> T deepCopy(T value) {
    if (value == null) return null;
    return copy(value, (Class<T>) value.getClass());
  }

  public static String write(Object value) {
    return MAPPER.writeValueAsString(value);
  }

  public static <T> T read(String json, Class<T> type) {
    return MAPPER.readValue(json, type);
  }
}
