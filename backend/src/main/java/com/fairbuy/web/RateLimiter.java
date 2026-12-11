package com.fairbuy.web;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.fairbuy.config.AppError;

/** Fixed-window, process-local rate limiting (parity with express-rate-limit usage; single instance only). */
public class RateLimiter {
  public static class RateLimited extends AppError {
    public final Map<String, Object> body;
    public RateLimited(String message) {
      super(429, message);
      this.body = Map.of("error", message);
    }
    public RateLimited(String message, String code) {
      super(429, message, code);
      this.body = Map.of("error", message, "code", code);
    }
  }

  private record Entry(long windowStart, int count) {}

  private final Map<String, Entry> entries = new ConcurrentHashMap<>();

  public void check(String key, int limit, long windowMs, String message) {
    check(key, limit, windowMs, message, null);
  }

  public void check(String key, int limit, long windowMs, String message, String code) {
    long now = System.currentTimeMillis();
    Entry updated = entries.compute(key, (k, entry) -> {
      if (entry == null || now - entry.windowStart() >= windowMs) return new Entry(now, 1);
      return new Entry(entry.windowStart(), entry.count() + 1);
    });
    if (entries.size() > 10000) {
      entries.entrySet().removeIf(e -> now - e.getValue().windowStart() >= windowMs);
    }
    if (updated.count() > limit) {
      throw code != null ? new RateLimited(message, code) : new RateLimited(message);
    }
  }
}
