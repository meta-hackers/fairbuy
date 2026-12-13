package com.fairbuy.web;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fairbuy.core.Currencies;
import com.fairbuy.core.ShoppingLocation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.LinkedHashMap;
import java.util.Map;
import org.hibernate.validator.constraints.UUID;

public final class Requests {
  private Requests() {}

  private static String trim(String value) { return value == null ? null : value.trim(); }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Access(@NotEmpty @Size(max = 500) String token) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Login(@NotEmpty @Size(max = 80) String username,
                      @NotEmpty @Size(max = 500) String password) {}

  public record Purge(@NotNull @UUID String confirmSessionId) {}

  public record Message(@NotEmpty @Size(max = 3000) String message) {
    public Message { message = trim(message); }
  }

  public record Preview(@NotNull @Size(min = 3, max = 3000) String text) {
    public Preview { text = trim(text); }
  }

  public record Missing(@NotNull @Size(min = 2, max = 120) String query) {
    public Missing { query = trim(query); }
  }

  public record Stage(@NotNull @Pattern(regexp = "ask|configure|discovery|buy") String stage) {}
  public record Sellers(@NotEmpty @Size(max = 100) String productId) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Selection(@NotEmpty @Size(max = 100) String productId) {}

  public record Coordinates(@NotNull @Min(-90) @Max(90) Double latitude,
                            @NotNull @Min(-180) @Max(180) Double longitude) {}

  public record Create(@Valid Location location) {}

  public record Location(@NotNull @Pattern(regexp = "[A-Z]{2}") String country,
                         @JsonProperty(required = true) @Size(max = 120) String city,
                         @JsonProperty(required = true) String currency) {
    public Location { city = trim(city); }
    @AssertTrue public boolean isCurrencySupported() {
      return currency == null || Currencies.isSupported(currency);
    }
    ShoppingLocation value() { return new ShoppingLocation(country, city, currency); }
  }

  public static final class UpdateLocation {
    @Valid final Location location;
    private boolean onlyIfMissing;

    @JsonCreator
    public UpdateLocation(@JsonProperty("country") String country,
                          @JsonProperty(value = "city", required = true) String city,
                          @JsonProperty(value = "currency", required = true) String currency) {
      location = new Location(country, city, currency);
    }

    @JsonSetter(nulls = Nulls.FAIL)
    public void setOnlyIfMissing(boolean value) { onlyIfMissing = value; }
    public boolean onlyIfMissing() { return onlyIfMissing; }
  }

  @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind", visible = true)
  @JsonSubTypes({
      @JsonSubTypes.Type(value = ImageUnavailable.class, name = "image_unavailable"),
      @JsonSubTypes.Type(value = BrowserError.class, names = {"runtime_error", "unhandled_rejection"})
  })
  public sealed interface ClientEvent permits ImageUnavailable, BrowserError {
    String kind();
    String traceId();
    String sessionId();
    default Map<String, Object> details() { return Map.of(); }
  }

  public record ImageUnavailable(String kind, @UUID String traceId, @NotNull @UUID String sessionId,
      @NotNull @Size(max = 100) @Pattern(regexp = "[\\w-]+") String productId) implements ClientEvent {}

  public record BrowserError(String kind, @UUID String traceId, @UUID String sessionId,
      @NotNull @Pattern(regexp = "Error|TypeError|ReferenceError|SyntaxError|RangeError|UnknownError") String errorType,
      @Size(max = 150) @Pattern(regexp = "/assets/[\\w.-]+\\.js") String asset,
      @Min(0) @Max(10_000_000) Integer line, @Min(0) @Max(10_000_000) Integer column) implements ClientEvent {
    @Override public Map<String, Object> details() {
      var fields = new LinkedHashMap<String, Object>();
      fields.put("errorType", errorType);
      if (asset != null) fields.put("asset", asset);
      if (line != null) fields.put("line", line);
      if (column != null) fields.put("column", column);
      return fields;
    }
  }
}
