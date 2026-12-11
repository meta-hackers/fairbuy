package com.fairbuy.images;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/** Low-level pinned fetch used by the image proxy and page reader (injectable for tests). */
public interface PinnedFetcher {
  record Response(int status, String location, String contentType, long contentLength, byte[] body, boolean tooLarge) {}

  Response fetch(String url, Map<String, String> headers, int maxBytes, Duration timeout)
      throws IOException, InterruptedException;
}
