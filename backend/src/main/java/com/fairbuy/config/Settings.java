package com.fairbuy.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import com.fairbuy.core.JsonUtils;
import tools.jackson.databind.JsonNode;

/**
 * Environment configuration — port of backend/src/settings.ts (Zod schema).
 * Precedence: explicit Spring `fairbuy.*` properties > process env > .env > .env.backoffice.
 */
public final class Settings {
  public final String NODE_ENV;
  public final String FAIRBUY_MODE;
  public final int PORT;
  public final String DATABASE_URL;
  public final String MODEL_API_KEY;
  public final String ASK_MODEL;
  public final String CONFIGURE_MODEL;
  public final String DISCOVERY_MODEL;
  public final String SELLER_SEARCH_MODEL;
  public final String ASK_REASONING_EFFORT;
  public final String CONFIGURE_REASONING_EFFORT;
  public final String DISCOVERY_REASONING_EFFORT;
  public final String SELLER_SEARCH_REASONING_EFFORT;
  public final String SEARCH_PROVIDER;
  public final String BRAVE_API_KEY;
  public final String IMAGE_PROXY_FALLBACK;
  public final int BRAVE_MIN_INTERVAL_MS;
  public final String CATALOG_URL;
  public final boolean CATALOG_SYNC_ON_START;
  public final String INSTANT_CLASSIFIER_PROVIDER;
  public final String ILLUSTRATION_CLASSIFIER_PROVIDER;
  public final String ILLUSTRATION_CLASSIFIER_MODEL;
  public final String INSTANT_CLASSIFIER_MODEL;
  public final String CLOUDFLARE_ACCOUNT_ID;
  public final String CLOUDFLARE_API_TOKEN;
  public final String APP_ACCESS_TOKEN;
  public final String APP_ORIGIN;
  public final String RENDER_EXTERNAL_URL;
  public final List<Admin> BACKOFFICE_ADMINS;
  public final Map<String, Rates> AI_PRICE_TABLE;

  public record Admin(String username, String passwordHash) {}
  public record Rates(double input, double output) {}

  private static final Set<String> EFFORTS = Set.of("minimal", "low", "medium", "high", "xhigh", "max");
  public static final String DEFAULT_CATALOG_URL = "https://meta-hackers.github.io/fairbuy-sources-catalog/sources.json";
  public static final String ONLY_INSTANT_MODEL = "@cf/meta/llama-3.1-8b-instruct-fp8-fast";

  private Settings(Function<String, String> get) {
    NODE_ENV = enumVal(get, "NODE_ENV", "development", Set.of("development", "test", "production"));
    FAIRBUY_MODE = enumVal(get, "FAIRBUY_MODE", "live", Set.of("live", "demo"));
    String portRaw = get.apply("PORT");
    PORT = (portRaw == null || portRaw.isBlank()) ? 4000 : parseInt(portRaw, "PORT");
    if (PORT < 1 || PORT > 65535) throw new IllegalStateException("Invalid PORT: must be between 1 and 65535");
    DATABASE_URL = orDefault(get.apply("DATABASE_URL"), "");
    MODEL_API_KEY = orDefault(get.apply("MODEL_API_KEY"), "");
    ASK_MODEL = orDefault(get.apply("ASK_MODEL"), "muse-spark-1.3-contributor");
    CONFIGURE_MODEL = orDefault(get.apply("CONFIGURE_MODEL"), "muse-spark-1.3-contributor");
    DISCOVERY_MODEL = orDefault(get.apply("DISCOVERY_MODEL"), "muse-spark-1.3-contributor");
    SELLER_SEARCH_MODEL = orDefault(get.apply("SELLER_SEARCH_MODEL"), "muse-spark-1.3-contributor");
    ASK_REASONING_EFFORT = enumVal(get, "ASK_REASONING_EFFORT", "low", EFFORTS);
    CONFIGURE_REASONING_EFFORT = enumVal(get, "CONFIGURE_REASONING_EFFORT", "low", EFFORTS);
    DISCOVERY_REASONING_EFFORT = enumVal(get, "DISCOVERY_REASONING_EFFORT", "xhigh", EFFORTS);
    SELLER_SEARCH_REASONING_EFFORT = enumVal(get, "SELLER_SEARCH_REASONING_EFFORT", "xhigh", EFFORTS);
    checkMaxEffort(ASK_MODEL, ASK_REASONING_EFFORT, "ASK_REASONING_EFFORT");
    checkMaxEffort(CONFIGURE_MODEL, CONFIGURE_REASONING_EFFORT, "CONFIGURE_REASONING_EFFORT");
    checkMaxEffort(DISCOVERY_MODEL, DISCOVERY_REASONING_EFFORT, "DISCOVERY_REASONING_EFFORT");
    checkMaxEffort(SELLER_SEARCH_MODEL, SELLER_SEARCH_REASONING_EFFORT, "SELLER_SEARCH_REASONING_EFFORT");
    SEARCH_PROVIDER = enumVal(get, "SEARCH_PROVIDER", "meta", Set.of("meta", "brave"));
    BRAVE_API_KEY = orDefault(get.apply("BRAVE_API_KEY"), "");
    IMAGE_PROXY_FALLBACK = enumVal(get, "IMAGE_PROXY_FALLBACK", "wsrv", Set.of("wsrv", "disabled"));
    String braveMs = get.apply("BRAVE_MIN_INTERVAL_MS");
    BRAVE_MIN_INTERVAL_MS = (braveMs == null || braveMs.isBlank()) ? 1100 : parseInt(braveMs, "BRAVE_MIN_INTERVAL_MS");
    if (BRAVE_MIN_INTERVAL_MS < 0 || BRAVE_MIN_INTERVAL_MS > 10000) {
      throw new IllegalStateException("Invalid BRAVE_MIN_INTERVAL_MS: must be between 0 and 10000");
    }
    String catalog = get.apply("CATALOG_URL");
    CATALOG_URL = catalog == null ? DEFAULT_CATALOG_URL : catalog.trim();
    if (!CATALOG_URL.isEmpty() && !isUrl(CATALOG_URL)) throw new IllegalStateException("Invalid CATALOG_URL");
    CATALOG_SYNC_ON_START = parseBoolString(get.apply("CATALOG_SYNC_ON_START"));
    INSTANT_CLASSIFIER_PROVIDER = enumVal(get, "INSTANT_CLASSIFIER_PROVIDER", "disabled", Set.of("disabled", "cloudflare"));
    ILLUSTRATION_CLASSIFIER_PROVIDER = enumVal(get, "ILLUSTRATION_CLASSIFIER_PROVIDER", "disabled", Set.of("disabled", "cloudflare"));
    ILLUSTRATION_CLASSIFIER_MODEL = orDefault(get.apply("ILLUSTRATION_CLASSIFIER_MODEL"), "@cf/ibm-granite/granite-4.0-h-micro");
    if (!Pattern.compile("^@(cf|hf)/[a-zA-Z0-9_-]+/[a-zA-Z0-9][a-zA-Z0-9._-]*$").matcher(ILLUSTRATION_CLASSIFIER_MODEL).matches()
        || ILLUSTRATION_CLASSIFIER_MODEL.length() > 200) {
      throw new IllegalStateException("Invalid ILLUSTRATION_CLASSIFIER_MODEL");
    }
    INSTANT_CLASSIFIER_MODEL = orDefault(get.apply("INSTANT_CLASSIFIER_MODEL"), ONLY_INSTANT_MODEL);
    if (!ONLY_INSTANT_MODEL.equals(INSTANT_CLASSIFIER_MODEL)) {
      throw new IllegalStateException("Invalid INSTANT_CLASSIFIER_MODEL: only " + ONLY_INSTANT_MODEL + " is accepted");
    }
    CLOUDFLARE_ACCOUNT_ID = orDefault(get.apply("CLOUDFLARE_ACCOUNT_ID"), "");
    if (!CLOUDFLARE_ACCOUNT_ID.isEmpty() && !Pattern.compile("^[a-fA-F0-9]{32}$").matcher(CLOUDFLARE_ACCOUNT_ID).matches()) {
      throw new IllegalStateException("Invalid CLOUDFLARE_ACCOUNT_ID");
    }
    CLOUDFLARE_API_TOKEN = orDefault(get.apply("CLOUDFLARE_API_TOKEN"), "");
    APP_ACCESS_TOKEN = orDefault(get.apply("APP_ACCESS_TOKEN"), "");
    APP_ORIGIN = orDefault(get.apply("APP_ORIGIN"), "");
    RENDER_EXTERNAL_URL = orDefault(get.apply("RENDER_EXTERNAL_URL"), "");
    BACKOFFICE_ADMINS = parseAdmins(orDefault(get.apply("BACKOFFICE_ADMINS"), "[]"));
    AI_PRICE_TABLE = parsePriceTable(orDefault(get.apply("AI_PRICE_TABLE"), "{\"*\":{\"input\":1,\"output\":3}}"));
    if ("production".equals(NODE_ENV) && DATABASE_URL.isBlank()) {
      throw new IllegalStateException("DATABASE_URL is required in production");
    }
  }

  public boolean hasDatabase() { return DATABASE_URL != null && !DATABASE_URL.isBlank(); }
  public boolean isProduction() { return "production".equals(NODE_ENV); }

  /** Convert a postgres:// URL to a JDBC URL for pgjdbc (params such as sslmode pass through). */
  public String jdbcUrl() {
    String url = DATABASE_URL.trim();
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

  // ---- construction ----

  public static Settings fromMap(Map<String, String> env) {
    return new Settings(env::get);
  }

  public static Settings fromEnvironment(org.springframework.core.env.Environment springEnv) {
    Map<String, String> fileEnv = loadDotEnvFiles();
    Map<String, String> props = new HashMap<>();
    // `fairbuy.env.<KEY>=...` allows tests/profiles to override any variable.
    if (springEnv instanceof org.springframework.core.env.AbstractEnvironment ae) {
      for (org.springframework.core.env.PropertySource<?> source : ae.getPropertySources()) {
        if (source instanceof org.springframework.core.env.EnumerablePropertySource<?> enumerable) {
          for (String key : enumerable.getPropertyNames()) {
            if (key.startsWith("fairbuy.env.")) {
              Object value = source.getProperty(key);
              if (value != null) props.put(key.substring("fairbuy.env.".length()), String.valueOf(value));
            }
          }
        }
      }
    }
    java.util.function.Function<String, String> get = key -> {
      String propKey = "fairbuy." + key.toLowerCase(Locale.ROOT).replace('_', '-');
      String v = springEnv.getProperty(propKey);
      if (v != null) return v;
      v = props.get(key);
      if (v != null) return v;
      v = System.getenv(key);
      if (v != null) return v;
      return fileEnv.get(key);
    };
    return new Settings(get);
  }

  static Map<String, String> loadDotEnvFiles() {
    Map<String, String> merged = new LinkedHashMap<>();
    for (String name : List.of(".env", ".env.backoffice")) {
      for (Path candidate : dotenvCandidates(name)) {
        if (Files.isRegularFile(candidate)) {
          Map<String, String> parsed = parseDotEnv(readQuietly(candidate));
          // Earlier files win (Node --env-file semantics).
          for (var e : parsed.entrySet()) merged.putIfAbsent(e.getKey(), e.getValue());
          break;
        }
      }
    }
    return merged;
  }

  private static List<Path> dotenvCandidates(String name) {
    List<Path> out = new ArrayList<>();
    Path cwd = Path.of("").toAbsolutePath();
    out.add(cwd.resolve(name));
    out.add(cwd.getParent() != null ? cwd.getParent().resolve(name) : cwd.resolve(name));
    Path home = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
    out.add(home.resolve(name));
    return out;
  }

  static Map<String, String> parseDotEnv(String content) {
    Map<String, String> out = new LinkedHashMap<>();
    if (content == null) return out;
    for (String rawLine : content.split("\\R")) {
      String line = rawLine.trim();
      if (line.isEmpty() || line.startsWith("#")) continue;
      if (line.startsWith("export ")) line = line.substring("export ".length()).trim();
      int eq = line.indexOf('=');
      if (eq <= 0) continue;
      String key = line.substring(0, eq).trim();
      String value = line.substring(eq + 1).trim();
      if (value.length() >= 2 && ((value.startsWith("'") && value.endsWith("'")) || (value.startsWith("\"") && value.endsWith("\"")))) {
        value = value.substring(1, value.length() - 1);
      }
      out.put(key, value);
    }
    return out;
  }

  private static String readQuietly(Path p) {
    try { return Files.readString(p); } catch (Exception e) { return ""; }
  }

  // ---- parsing helpers ----

  private static String orDefault(String v, String def) { return v == null ? def : v; }

  private static String enumVal(Function<String, String> get, String key, String def, Set<String> allowed) {
    String v = get.apply(key);
    if (v == null) return def;
    if (!allowed.contains(v)) throw new IllegalStateException("Invalid " + key + ": " + v);
    return v;
  }

  private static int parseInt(String v, String key) {
    try { return Integer.parseInt(v.trim()); }
    catch (Exception e) { throw new IllegalStateException("Invalid " + key + ": " + v); }
  }

  private static boolean parseBoolString(String v) {
    if (v == null) return false;
    if ("true".equals(v)) return true;
    if ("false".equals(v)) return false;
    throw new IllegalStateException("Invalid boolean value: " + v);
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
          || !Pattern.compile("^[a-zA-Z0-9_.-]+$").matcher(username).matches()) {
        throw new IllegalStateException("Invalid admin username");
      }
      if ((password == null) == (passwordHash == null)) {
        throw new IllegalStateException("Admin " + username + " must have exactly one of password/passwordHash");
      }
      if (!seen.add(username.toLowerCase(Locale.ROOT))) {
        throw new IllegalStateException("Admin usernames must be unique");
      }
      if (passwordHash != null) {
        if (!Pattern.compile("^scrypt:[a-f0-9]{32}:[a-f0-9]{128}$").matcher(passwordHash).matches()) {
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
    Rates r = AI_PRICE_TABLE.get(model);
    return r != null ? r : AI_PRICE_TABLE.get("*");
  }
}
