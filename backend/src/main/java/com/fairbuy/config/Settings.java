package com.fairbuy.config;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import jakarta.validation.constraints.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;
import com.fairbuy.core.JsonUtils;
import tools.jackson.databind.JsonNode;

@Validated
@ConfigurationProperties("fairbuy")
public record Settings(
    @Pattern(regexp = "development|test|production") String environment,
    @Pattern(regexp = "live|demo") String mode,
    String databaseUrl,
    String modelApiKey,
    String askModel,
    String configureModel,
    String discoveryModel,
    String sellerSearchModel,
    @Pattern(regexp = Settings.EFFORTS) String askReasoningEffort,
    @Pattern(regexp = Settings.EFFORTS) String configureReasoningEffort,
    @Pattern(regexp = Settings.EFFORTS) String discoveryReasoningEffort,
    @Pattern(regexp = Settings.EFFORTS) String sellerSearchReasoningEffort,
    @Pattern(regexp = "meta|brave") String searchProvider,
    String braveApiKey,
    @Pattern(regexp = "wsrv|disabled") String imageProxyFallback,
    @Min(0) @Max(10000) int braveMinIntervalMs,
    String catalogUrl,
    boolean catalogSyncOnStart,
    @Pattern(regexp = "disabled|cloudflare") String instantClassifierProvider,
    @Pattern(regexp = "disabled|cloudflare") String illustrationClassifierProvider,
    @Size(max = 200) @Pattern(regexp = "@(cf|hf)/[a-zA-Z0-9_-]+/[a-zA-Z0-9][a-zA-Z0-9._-]*") String illustrationClassifierModel,
    @Pattern(regexp = "@cf/meta/llama-3[.]1-8b-instruct-fp8-fast") String instantClassifierModel,
    @Pattern(regexp = "(?:[a-fA-F0-9]{32})?") String cloudflareAccountId,
    String cloudflareApiToken,
    String appAccessToken,
    String appOrigin,
    String renderExternalUrl,
    Admins backofficeAdmins,
    Prices aiPriceTable) {
  private static final String EFFORTS = "minimal|low|medium|high|xhigh|max";
  public record Admin(String username, String passwordHash) {}
  public record Rates(double input, double output) {}

  public record Admins(List<Admin> entries) {
    public static Admins valueOf(String json) { return new Admins(parseAdmins(unquote(json))); }
  }
  public record Prices(Map<String, Rates> entries) {
    public static Prices valueOf(String json) { return new Prices(parsePriceTable(unquote(json))); }
  }

  @Override public String toString() { return "Settings[mode=" + mode + "]"; }

  public Settings {
    catalogUrl = catalogUrl.trim();
    if (!catalogUrl.isEmpty() && !isUrl(catalogUrl)) throw new IllegalStateException("Invalid CATALOG_URL");
    if ("production".equals(environment) && databaseUrl.isBlank()) throw new IllegalStateException("DATABASE_URL is required in production");
    checkMaxEffort(askModel, askReasoningEffort, "ASK_REASONING_EFFORT");
    checkMaxEffort(configureModel, configureReasoningEffort, "CONFIGURE_REASONING_EFFORT");
    checkMaxEffort(discoveryModel, discoveryReasoningEffort, "DISCOVERY_REASONING_EFFORT");
    checkMaxEffort(sellerSearchModel, sellerSearchReasoningEffort, "SELLER_SEARCH_REASONING_EFFORT");
  }

  // Local admin tooling wraps JSON in single quotes in .env.backoffice.
  private static String unquote(String value) {
    return value.length() >= 2 && value.startsWith("'") && value.endsWith("'")
        ? value.substring(1, value.length() - 1) : value;
  }

  public boolean hasDatabase() { return databaseUrl != null && !databaseUrl.isBlank(); }
  public boolean isProduction() { return "production".equals(environment); }

  /** Convert a postgres:// URL to a JDBC URL for pgjdbc (params such as sslmode pass through). */
  public String jdbcUrl() {
    String url = databaseUrl.trim();
    try {
      java.net.URI uri = java.net.URI.create(url.startsWith("jdbc:") ? url.substring("jdbc:".length()) : url);
      String userInfo = uri.getRawUserInfo();
      if (userInfo == null) {
        return url.startsWith("jdbc:") ? url : "jdbc:" + url;
      }
      // pgjdbc does not accept user-only userinfo ("user@host"); move credentials
      // into user=/password= query parameters (percent-decoded first).
      String user = userInfo;
      String password = null;
      int colon = userInfo.indexOf(':');
      if (colon >= 0) {
        user = userInfo.substring(0, colon);
        password = userInfo.substring(colon + 1);
      }
      user = java.net.URLDecoder.decode(user, java.nio.charset.StandardCharsets.UTF_8);
      if (password != null) password = java.net.URLDecoder.decode(password, java.nio.charset.StandardCharsets.UTF_8);
      StringBuilder sb = new StringBuilder("jdbc:postgresql://");
      if (uri.getHost() != null) sb.append(uri.getHost());
      if (uri.getPort() >= 0) sb.append(":").append(uri.getPort());
      sb.append(uri.getRawPath() == null ? "" : uri.getRawPath());
      List<String> params = new ArrayList<>();
      if (uri.getRawQuery() != null && !uri.getRawQuery().isBlank()) params.add(uri.getRawQuery());
      params.add("user=" + java.net.URLEncoder.encode(user, java.nio.charset.StandardCharsets.UTF_8));
      if (password != null) params.add("password=" + java.net.URLEncoder.encode(password, java.nio.charset.StandardCharsets.UTF_8));
      sb.append("?").append(String.join("&", params));
      return sb.toString();
    } catch (Exception e) {
      if (url.startsWith("postgresql://")) return "jdbc:" + url;
      if (url.startsWith("postgres://")) return "jdbc:postgresql://" + url.substring("postgres://".length());
      return url;
    }
  }

  private static boolean isUrl(String v) {
    try { new java.net.URI(v); return v.contains("://"); } catch (Exception e) { return false; }
  }

  private static void checkMaxEffort(String model, String effort, String effortKey) {
    if ("max".equals(effort) && model.endsWith("-contributor")) {
      throw new IllegalStateException("\"max\" reasoning is not available with " + model + " (" + effortKey + ")");
    }
  }

  static List<Admin> parseAdmins(String json) {
    JsonNode root;
    try { root = JsonUtils.MAPPER.readTree(json); }
    catch (Exception e) { throw new IllegalStateException("Invalid BACKOFFICE_ADMINS JSON", e); }
    if (!root.isArray()) throw new IllegalStateException("BACKOFFICE_ADMINS must be a JSON array");
    if (root.size() > 100) throw new IllegalStateException("BACKOFFICE_ADMINS: at most 100 admins");
    List<Admin> out = new ArrayList<>();
    java.util.Set<String> seen = new HashSet<>();
    for (JsonNode node : root) {
      String username = node.path("username").asString(null);
      String password = node.path("password").asString(null);
      String passwordHash = node.path("passwordHash").asString(null);
      if (username == null || username.isBlank() || username.length() > 80
          || !java.util.regex.Pattern.compile("^[a-zA-Z0-9_.-]+$").matcher(username).matches()) {
        throw new IllegalStateException("Invalid admin username");
      }
      if ((password == null) == (passwordHash == null)) {
        throw new IllegalStateException("Admin " + username + " must have exactly one of password/passwordHash");
      }
      if (!seen.add(username.toLowerCase(Locale.ROOT))) {
        throw new IllegalStateException("Admin usernames must be unique");
      }
      if (passwordHash != null) {
        if (!java.util.regex.Pattern.compile("^scrypt:[a-f0-9]{32}:[a-f0-9]{128}$").matcher(passwordHash).matches()) {
          throw new IllegalStateException("Invalid passwordHash for admin " + username);
        }
        out.add(new Admin(username, passwordHash));
      } else {
        if (password.isEmpty() || password.length() > 500) throw new IllegalStateException("Invalid password for admin " + username);
        // Deterministic per-user salt (same scheme as settings.ts) so sessions survive restarts;
        // plaintext never enters Settings beyond this conversion.
        String salt = Scrypt.sha256Hex("fairbuy-admin:" + username.toLowerCase(Locale.ROOT)).substring(0, 32);
        out.add(new Admin(username, Scrypt.hashWithSalt(password, salt)));
      }
    }
    return List.copyOf(out);
  }

  static Map<String, Rates> parsePriceTable(String json) {
    JsonNode root;
    try { root = JsonUtils.MAPPER.readTree(json); }
    catch (Exception e) { throw new IllegalStateException("Invalid AI_PRICE_TABLE JSON", e); }
    if (!root.isObject()) throw new IllegalStateException("AI_PRICE_TABLE must be a JSON object");
    Map<String, Rates> out = new LinkedHashMap<>();
    for (var e : root.properties()) {
      JsonNode v = e.getValue();
      double input = v.path("input").asDouble(Double.NaN);
      double output = v.path("output").asDouble(Double.NaN);
      if (!Double.isFinite(input) || input < 0 || !Double.isFinite(output) || output < 0) {
        throw new IllegalStateException("Invalid AI_PRICE_TABLE entry for " + e.getKey());
      }
      out.put(e.getKey(), new Rates(input, output));
    }
    return Map.copyOf(out);
  }

  public Rates ratesFor(String model) {
    Rates r = aiPriceTable.entries().get(model);
    return r != null ? r : aiPriceTable.entries().get("*");
  }
}
