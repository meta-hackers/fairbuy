package com.fairbuy.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import com.fairbuy.config.AppError;
import com.fairbuy.core.CountryCurrencies;
import com.fairbuy.core.ShoppingLocation;
import tools.jackson.databind.JsonNode;

/** City-level reverse geocoding — port of backend/src/location.ts. Never persists precise coordinates. */
public class LocationResolver {
  private record Cached(long at, ShoppingLocation location) {}

  private final HttpClient client;
  private final String baseUrl;
  private final Map<String, Cached> cache = new LinkedHashMap<>();
  private final Map<String, CompletableFuture<ShoppingLocation>> pending = new ConcurrentHashMap<>();
  private long nextRequestAt = 0;

  public LocationResolver() {
    this(HttpClient.newHttpClient(), "https://nominatim.openstreetmap.org/reverse");
  }

  public LocationResolver(HttpClient client, String baseUrl) {
    this.client = client;
    this.baseUrl = baseUrl;
  }

  public ShoppingLocation reverse(double latitude, double longitude) {
    String lat = String.format(Locale.ROOT, "%.2f", latitude);
    String lon = String.format(Locale.ROOT, "%.2f", longitude);
    String key = lat + "," + lon;
    synchronized (cache) {
      Cached cached = cache.get(key);
      if (cached != null && System.currentTimeMillis() - cached.at() < 86_400_000L) return cached.location();
    }
    CompletableFuture<ShoppingLocation> existing = pending.get(key);
    if (existing != null) return existing.join();
    synchronized (this) {
      if (System.currentTimeMillis() < nextRequestAt) {
        throw new AppError(503, "Location lookup is busy. Try again shortly or set your location manually.");
      }
      nextRequestAt = System.currentTimeMillis() + 1100;
    }
    CompletableFuture<ShoppingLocation> future = new CompletableFuture<>();
    CompletableFuture<ShoppingLocation> raced = pending.putIfAbsent(key, future);
    if (raced != null) return raced.join();
    try {
      ShoppingLocation location = lookup(lat, lon);
      synchronized (cache) {
        if (cache.size() >= 500) {
          var first = cache.keySet().iterator();
          if (first.hasNext()) cache.remove(first.next());
        }
        cache.put(key, new Cached(System.currentTimeMillis(), location));
      }
      future.complete(location);
      return location;
    } catch (RuntimeException e) {
      future.completeExceptionally(e);
      throw e;
    } finally {
      pending.remove(key, future);
    }
  }

  private ShoppingLocation lookup(String lat, String lon) {
    try {
      String url = baseUrl + "?lat=" + lat + "&lon=" + lon + "&format=jsonv2&zoom=10&addressdetails=1&accept-language=en";
      HttpRequest request = HttpRequest.newBuilder(URI.create(url))
          .timeout(Duration.ofSeconds(5))
          .header("User-Agent", "FairBuy/1.0 (https://github.com/meta-hackers/fairbuy)")
          .header("Accept", "application/json")
          .GET()
          .build();
      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() < 200 || response.statusCode() >= 300) throw new IllegalStateException("status");
      JsonNode data = com.fairbuy.core.JsonUtils.MAPPER.readTree(response.body());
      JsonNode address = data.path("address");
      String country = address.path("country_code").isTextual() ? address.path("country_code").asString().toUpperCase(Locale.ROOT) : "";
      String city = null;
      for (String field : new String[]{"city", "town", "village", "municipality", "state"}) {
        JsonNode v = address.get(field);
        if (v != null && v.isTextual() && !v.asString().isBlank()) { city = v.asString(); break; }
      }
      if (!country.matches("^[A-Z]{2}$")) throw new IllegalStateException("country");
      return new ShoppingLocation(country,
          city != null ? city.substring(0, Math.min(120, city.length())) : null,
          CountryCurrencies.currencyForCountry(country));
    } catch (AppError e) {
      throw e;
    } catch (Exception e) {
      throw new AppError(503, "Could not determine your city and country. You can set your shopping location manually.");
    }
  }
}
