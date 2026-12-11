package com.fairbuy.config;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import com.fairbuy.core.JsonUtils;
import tools.jackson.databind.node.ObjectNode;

/** One-line structured JSON logs; never pass chat text, prompts, secrets or provider bodies. */
public final class Logger {
  private Logger() {}

  private static boolean quietInfo() {
    return "test".equals(System.getenv("NODE_ENV")) && !"1".equals(System.getenv("FAIRBUY_LOG"));
  }

  private static void line(String level, String event, Map<String, ?> fields) {
    if ("info".equals(level) && quietInfo()) return;
    ObjectNode entry = JsonUtils.MAPPER.createObjectNode();
    entry.put("time", Instant.now().toString());
    entry.put("level", level);
    entry.put("event", event);
    if (fields != null) {
      for (var e : fields.entrySet()) {
        Object v = e.getValue();
        if (v == null) entry.putNull(e.getKey());
        else if (v instanceof String s) entry.put(e.getKey(), s);
        else if (v instanceof Number n) entry.set(e.getKey(), JsonUtils.MAPPER.valueToTree(n));
        else if (v instanceof Boolean b) entry.put(e.getKey(), b);
        else entry.set(e.getKey(), JsonUtils.MAPPER.valueToTree(v));
      }
    }
    String text = JsonUtils.MAPPER.writeValueAsString(entry);
    if ("error".equals(level)) System.err.println(text);
    else System.out.println(text);
  }

  public static Map<String, Object> fields(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
    return m;
  }

  public static void info(String event) { line("info", event, null); }
  public static void info(String event, Map<String, ?> fields) { line("info", event, fields); }
  public static void warn(String event) { line("warn", event, null); }
  public static void warn(String event, Map<String, ?> fields) { line("warn", event, fields); }
  public static void error(String event) { line("error", event, null); }
  public static void error(String event, Map<String, ?> fields) { line("error", event, fields); }

  public static long elapsedMs(long startedAt) { return System.currentTimeMillis() - startedAt; }
}
