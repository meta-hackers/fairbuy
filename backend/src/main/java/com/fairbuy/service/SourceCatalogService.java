package com.fairbuy.service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Settings;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.SourceEntry;
import com.fairbuy.core.Sources;
import com.fairbuy.store.Store;
import tools.jackson.databind.JsonNode;

/**
 * Database-backed catalog cache — port of backend/src/source-catalog.ts.
 * No bundled snapshot: startup loads the last complete sync from PostgreSQL;
 * a failed sync never clears the last-known-good catalog.
 */
public class SourceCatalogService implements LiveCatalogLoader {
  public record CatalogStatus(String source, String url, String fetchedAt, String version, int count, String error) {}

  private final Settings config;
  private final Store repository;
  private final HttpClient client;
  private final String catalogUrlOverride;

  private List<SourceEntry> entries = List.of();
  private String source = "database";
  private String fetchedAt = null;
  private String version = sourceCatalogVersion(List.of());
  private String error = null;
  private boolean loaded = false;

  public SourceCatalogService(Settings config, Store repository) {
    this(config, repository, HttpClient.newHttpClient(), null);
  }

  public SourceCatalogService(Settings config, Store repository, HttpClient client, String catalogUrlOverride) {
    this.config = config;
    this.repository = repository;
    this.client = client;
    this.catalogUrlOverride = catalogUrlOverride;
  }

  public static String sourceCatalogVersion(List<SourceEntry> entries) {
    List<SourceEntry> sorted = new ArrayList<>(entries);
    sorted.sort(Comparator.comparing(e -> e.domain));
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(JsonUtils.write(sorted).getBytes(StandardCharsets.UTF_8))).substring(0, 12);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public synchronized List<SourceEntry> effective() {
    ensureLoadedLocked();
    return entries;
  }

  public synchronized CatalogStatus status() {
    return new CatalogStatus(source, config.catalogUrl() == null || config.catalogUrl().isEmpty() ? null : config.catalogUrl(),
        fetchedAt, version, entries.size(), error);
  }

  public synchronized CatalogStatus load() {
    ensureLoadedLocked();
    return status();
  }

  public synchronized CatalogStatus sync() {
    ensureLoadedLocked();
    String value = catalogUrlOverride != null ? catalogUrlOverride : config.catalogUrl();
    if (value == null || value.isEmpty()) return fail("No catalog URL is configured.");
    URI url;
    try { url = URI.create(value); }
    catch (Exception e) { return fail("The catalog URL is invalid."); }
    if (!"https".equalsIgnoreCase(url.getScheme())) return fail("The catalog URL must use HTTPS.");
    long started = System.currentTimeMillis();
    HttpResponse<String> response;
    try {
      HttpRequest request = HttpRequest.newBuilder(url)
          .timeout(Duration.ofSeconds(10))
          .header("Accept", "application/json")
          .header("User-Agent", "FairBuy/1.0")
          .GET()
          .build();
      // redirect: NEVER (HttpClient default NEVER when built without followRedirects)
      response = client.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (Exception e) {
      return fail("The catalog host could not be reached.");
    }
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      return fail("The catalog request failed (" + response.statusCode() + ").");
    }
    String text = response.body();
    if (text == null || text.length() > 512 * 1024) return fail("The catalog response is too large.");
    JsonNode payload;
    try { payload = JsonUtils.MAPPER.readTree(text); }
    catch (Exception e) { return fail("The catalog is not valid JSON."); }
    JsonNode schemaVersion = payload.path("schemaVersion");
    JsonNode entriesNode = payload.path("entries");
    if (payload == null || !payload.isObject() || !schemaVersion.isNumber() || schemaVersion.intValue() != 1
        || !entriesNode.isArray()) {
      return fail("The catalog must be a schemaVersion 1 envelope with an entries array.");
    }
    List<SourceEntry> incoming = new ArrayList<>();
    for (JsonNode node : entriesNode) {
      try {
        incoming.add(JsonUtils.MAPPER.readValue(node.toString(), SourceEntry.class));
      } catch (Exception e) {
        return fail("The catalog entries failed validation.");
      }
    }
    List<SourceEntry> validated;
    try {
      validated = Sources.validateSourceCatalog(incoming);
    } catch (Sources.CatalogValidationException e) {
      String summary = String.join("; ", e.issues.subList(0, Math.min(3, e.issues.size())).stream()
          .map(i -> formatIssue(i)).toList());
      return fail("The catalog has " + e.issues.size() + " validation issue(s): " + summary
          + (e.issues.size() > 3 ? " (+" + (e.issues.size() - 3) + " more; see logs)" : ""));
    }
    if (validated.isEmpty()) return fail("The catalog has no entries.");
    String newVersion = sourceCatalogVersion(validated);
    String now = Instant.now().toString();
    try {
      repository.replaceSourceCatalog(new Store.PersistedSourceCatalog(validated, url.toString(), now, newVersion));
    } catch (RuntimeException e) {
      return fail("The catalog could not be saved to the database.");
    }
    this.entries = validated;
    this.source = "github";
    this.fetchedAt = now;
    this.version = newVersion;
    this.error = null;
    this.loaded = true;
    Logger.info("source_catalog.synced", Logger.fields("entries", validated.size(), "version", newVersion,
        "durationMs", System.currentTimeMillis() - started));
    return status();
  }

  private static String formatIssue(Sources.CatalogIssue issue) {
    String location = "entries[" + issue.index() + "]"
        + (issue.domain() != null ? " (" + issue.domain() + ")" : "")
        + (issue.path() != null && !issue.path().isEmpty() ? "." + issue.path() : "");
    return location + ": " + issue.message();
  }

  private void ensureLoadedLocked() {
    if (loaded) return;
    try {
      Store.PersistedSourceCatalog stored = repository.loadSourceCatalog();
      if (stored == null) {
        this.entries = List.of();
        this.source = "database";
        this.fetchedAt = null;
        this.version = sourceCatalogVersion(List.of());
        this.error = null;
        this.loaded = true;
        Logger.info("source_catalog.empty");
        return;
      }
      List<SourceEntry> validated = Sources.validateSourceCatalog(new ArrayList<>(stored.entries()));
      this.entries = validated;
      this.source = "database";
      this.fetchedAt = stored.fetchedAt();
      this.version = stored.version() != null && !stored.version().isEmpty() ? stored.version() : sourceCatalogVersion(validated);
      this.error = null;
      this.loaded = true;
      Logger.info("source_catalog.loaded", Logger.fields("entries", validated.size(), "version", this.version));
    } catch (RuntimeException e) {
      this.error = "The persisted source catalog could not be read.";
      Logger.error("source_catalog.load.failed");
    }
  }

  private CatalogStatus fail(String message) {
    this.error = message;
    Logger.warn("source_catalog.sync.failed", Logger.fields("error", message));
    return status();
  }
}
