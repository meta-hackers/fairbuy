package com.fairbuy.ai;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Settings;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.SourceInfo;
import com.fairbuy.diagnostics.UsageStore;
import com.fairbuy.images.Links;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Meta Model API Responses client — port of backend/src/ai/meta.ts. Every call streams. */
public class MetaClient {
  public record Research(String text, List<SourceInfo> sources, Map<String, String> images) {
    public Research(String text, List<SourceInfo> sources) { this(text, sources, null); }
  }

  public record MetaResponse(String status, JsonNode usage, JsonNode root) {}

  private final Settings config;
  private final HttpClient client;
  private final String endpoint;

  public MetaClient(Settings config) {
    this(config, defaultClient(), "https://api.meta.ai/v1/responses");
  }

  public MetaClient(Settings config, HttpClient client, String endpoint) {
    this.config = config;
    this.client = client;
    this.endpoint = endpoint;
  }

  static HttpClient defaultClient() {
    return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
  }

  public void ensureConfigured() {
    if (config.modelApiKey() == null || config.modelApiKey().isBlank()) {
      throw new AppError(503, "Add MODEL_API_KEY in Render to enable the AI assistant. No demo results have been substituted.", "AI_NOT_CONFIGURED");
    }
    if ("brave".equals(config.searchProvider()) && (config.braveApiKey() == null || config.braveApiKey().isBlank())) {
      throw new AppError(503, "Add BRAVE_API_KEY or set SEARCH_PROVIDER=meta.", "SEARCH_NOT_CONFIGURED");
    }
  }

  public record ResponseResult(MetaResponse data, String text, List<JsonNode> content) {}

  public ResponseResult response(String model, String instructions, Object input, Map<String, Object> extra,
                                 Consumer<String> onText, Supplier<Boolean> cancelled) {
    String operation = extra != null && extra.containsKey("tools") ? "research" : "generation";
    long started = System.currentTimeMillis();
    boolean[] reported = {false};
    try {
      ResponseResult result = responseTracked(model, instructions, input, extra, onText,
          (status, usage) -> {
            reported[0] = true;
            UsageStore.recordUsage("meta", model, operation, status, System.currentTimeMillis() - started, usage, config.aiPriceTable().entries());
          }, cancelled);
      return result;
    } finally {
      if (!reported[0]) {
        UsageStore.recordUsage("meta", model, operation, "failed", System.currentTimeMillis() - started);
      }
    }
  }

  private ResponseResult responseTracked(String model, String instructions, Object input, Map<String, Object> extra,
      Consumer<String> onText, java.util.function.BiConsumer<String, JsonNode> report, Supplier<Boolean> cancelled) {
    ensureConfigured();
    long started = System.currentTimeMillis();
    Logger.info("ai.request.started", Logger.fields("model", model, "stream", true,
        "tools", extra != null && extra.get("tools") instanceof List<?> l ? l.size() : 0));
    ObjectNode body = JsonUtils.MAPPER.createObjectNode();
    body.put("model", model);
    body.put("instructions", instructions);
    body.put("input", input instanceof String s ? s : JsonUtils.write(input));
    body.put("store", false);
    body.put("stream", true);
    body.put("max_output_tokens", 10000);
    if (extra != null) {
      for (var e : extra.entrySet()) body.set(e.getKey(), JsonUtils.MAPPER.valueToTree(e.getValue()));
    }
    HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
        .timeout(Duration.ofMinutes(10))
        .header("Authorization", "Bearer " + config.modelApiKey())
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.write(body)))
        .build();
    HttpResponse<java.util.stream.Stream<String>> httpResponse;
    try {
      var future = client.sendAsync(request, HttpResponse.BodyHandlers.ofLines());
      // Poll cancellation while waiting for headers.
      while (!future.isDone()) {
        if (cancelled != null && cancelled.get()) {
          future.cancel(true);
          Logger.warn("ai.request.aborted", Logger.fields("model", model,
              "durationMs", System.currentTimeMillis() - started));
          throw new AppError(504, "The AI request was stopped at the search time limit.", "AI_ABORTED");
        }
        try { httpResponse = future.get(100, TimeUnit.MILLISECONDS); break; }
        catch (java.util.concurrent.TimeoutException ignored) { }
        catch (java.util.concurrent.ExecutionException ee) {
          throw new IOException(ee.getCause());
        }
      }
      httpResponse = future.get(100, TimeUnit.MILLISECONDS);
    } catch (AppError e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AppError(502, "The AI provider timed out or could not be reached. Please retry.", "AI_UNREACHABLE");
    } catch (Exception e) {
      if (cancelled != null && cancelled.get()) {
        Logger.warn("ai.request.aborted", Logger.fields("model", model,
            "durationMs", System.currentTimeMillis() - started));
        throw new AppError(504, "The AI request was stopped at the search time limit.", "AI_ABORTED");
      }
      Logger.error("ai.request.unreachable", Logger.fields("model", model,
          "durationMs", System.currentTimeMillis() - started));
      throw new AppError(502, "The AI provider timed out or could not be reached. Please retry.", "AI_UNREACHABLE");
    }
    if (httpResponse.statusCode() < 200 || httpResponse.statusCode() >= 300) {
      String errorBody = httpResponse.body() == null ? "" : httpResponse.body().collect(Collectors.joining("\n"));
      String code = null, type = null, param = null;
      try {
        JsonNode parsed = JsonUtils.MAPPER.readTree(errorBody);
        JsonNode err = parsed.path("error");
        code = err.path("code").isTextual() ? err.path("code").asString() : null;
        type = err.path("type").isTextual() ? err.path("type").asString() : null;
        param = err.path("param").isTextual() ? err.path("param").asString() : null;
      } catch (Exception ignored) { }
      Logger.error("ai.request.failed", Logger.fields("status", httpResponse.statusCode(), "model", model,
          "durationMs", System.currentTimeMillis() - started, "code", code, "type", type, "param", param,
          "requestId", httpResponse.headers().firstValue("x-request-id").orElse(null)));
      int status = httpResponse.statusCode();
      if (status == 429) throw new AppError(503, "The AI provider is rate-limited or out of credit. Check your Meta Model API account and retry.", "AI_RATE_LIMITED");
      if (status == 401 || status == 403) throw new AppError(503, "Meta Model API rejected the configured credentials or model access. Check the Render settings.", "AI_ACCESS_DENIED");
      if (status == 504) throw new AppError(502, "The AI provider timed out before finishing. Please retry; a shorter request is more likely to complete.", "AI_TIMED_OUT");
      if (status == 404 && "model_not_found".equals(code)) {
        throw new AppError(503, "The configured Meta model is not available for this API key or deployment region. Meta Model API is not enabled in every region; deploy in a supported region or check the model names.", "AI_MODEL_UNAVAILABLE");
      }
      throw new AppError(502, "The AI provider rejected the request. Check that the configured model supports Responses and the requested tools.", "AI_PROVIDER_ERROR");
    }
    MetaResponse data = readStream(httpResponse.body(), onText, cancelled, model, started);
    report.accept(data.status(), data.usage());
    if (!"completed".equals(data.status())) {
      String reason = data.root() != null ? data.root().path("incomplete_details").path("reason").asString(null) : null;
      Logger.error("ai.response.incomplete", Logger.fields("status", data.status(), "model", model,
          "durationMs", System.currentTimeMillis() - started, "reason", reason));
      throw new AppError(502, "The AI response was incomplete. Try a shorter request.", "AI_INCOMPLETE");
    }
    List<JsonNode> content = new ArrayList<>();
    StringBuilder text = new StringBuilder();
    int outputItems = 0;
    if (data.root() != null && data.root().path("output").isArray()) {
      outputItems = data.root().path("output").size();
      for (JsonNode o : data.root().path("output")) {
        if (o.path("content").isArray()) {
          for (JsonNode c : o.path("content")) {
            content.add(c);
            if ("output_text".equals(c.path("type").asString(null))) {
              if (text.length() > 0) text.append("\n");
              text.append(c.path("text").asString(""));
            }
          }
        }
      }
    }
    if (text.isEmpty()) throw new AppError(502, "The AI could not answer this request. Try rephrasing it.", "AI_EMPTY_RESPONSE");
    Logger.info("ai.request.completed", Logger.fields("model", model,
        "durationMs", System.currentTimeMillis() - started, "outputChars", text.length(), "outputItems", outputItems));
    return new ResponseResult(data, text.toString(), content);
  }

  private MetaResponse readStream(java.util.stream.Stream<String> lines, Consumer<String> onText,
                                  Supplier<Boolean> cancelled, String model, long started) {
    StringBuilder eventData = new StringBuilder();
    java.util.Iterator<String> it = lines.iterator();
    while (true) {
      if (cancelled != null && cancelled.get()) {
        Logger.warn("ai.request.aborted", Logger.fields("model", model,
            "durationMs", System.currentTimeMillis() - started));
        throw new AppError(504, "The AI request was stopped at the search time limit.", "AI_ABORTED");
      }
      boolean hasNext;
      try { hasNext = it.hasNext(); }
      catch (RuntimeException e) {
        if (cancelled != null && cancelled.get()) {
          throw new AppError(504, "The AI request was stopped at the search time limit.", "AI_ABORTED");
        }
        throw new AppError(502, "The AI response stream ended before completion. Please retry.", "AI_INCOMPLETE");
      }
      if (!hasNext) break;
      String line = it.next();
      if (line.isEmpty()) {
        String payload = eventData.toString().trim();
        eventData.setLength(0);
        if (payload.isEmpty() || payload.equals("[DONE]")) continue;
        MetaResponse terminal = handlePayload(payload, onText);
        if (terminal != null) return terminal;
        continue;
      }
      if (line.startsWith("data: ")) {
        if (eventData.length() > 0) eventData.append("\n");
        eventData.append(line.substring(6).trim());
      }
    }
    // Some providers send the terminal event without a trailing blank line.
    String payload = eventData.toString().trim();
    if (!payload.isEmpty() && !payload.equals("[DONE]")) {
      MetaResponse terminal = handlePayload(payload, onText);
      if (terminal != null) return terminal;
    }
    throw new AppError(502, "The AI response stream ended before completion. Please retry.", "AI_INCOMPLETE");
  }

  private MetaResponse handlePayload(String payload, Consumer<String> onText) {
    JsonNode message;
    try { message = JsonUtils.MAPPER.readTree(payload); }
    catch (Exception e) { return null; }
    String type = message.path("type").asString(null);
    if ("response.output_text.delta".equals(type) && message.path("delta").isTextual() && onText != null) {
      onText.accept(message.path("delta").asString());
      return null;
    }
    if ("response.completed".equals(type) || "response.failed".equals(type) || "response.incomplete".equals(type)) {
      JsonNode response = message.path("response");
      try {
        String status = response.path("status").asString();
        if (status == null || status.isEmpty()) throw new IllegalStateException("status");
        JsonNode usage = response.has("usage") && !response.path("usage").isNull() ? response.path("usage") : null;
        return new MetaResponse(status, usage, response);
      } catch (Exception e) {
        throw new AppError(502, "The AI provider returned an invalid response. Please retry.", "AI_INVALID_RESPONSE");
      }
    }
    return null;
  }

  /** Schema-constrained structured call; returns parsed JSON for the caller to validate/map. */
  public JsonNode structured(String model, String instructions, Object input, JsonNode schema,
                             Map<String, Object> extra, Consumer<String> onText, Supplier<Boolean> cancelled) {
    Map<String, Object> merged = new LinkedHashMap<>();
    if (extra != null) merged.putAll(extra);
    ObjectNode format = JsonUtils.MAPPER.createObjectNode();
    ObjectNode fmt = format.putObject("format");
    fmt.put("type", "json_schema");
    fmt.put("name", "fairbuy_result");
    fmt.put("strict", false);
    fmt.set("schema", schema);
    merged.put("text", format);
    ResponseResult result = response(model, instructions, input, merged, onText, cancelled);
    try {
      return JsonUtils.MAPPER.readTree(result.text());
    } catch (Exception e) {
      throw new AppError(502, "The AI returned data that failed validation. Nothing was changed; please retry.", "AI_INVALID_DATA");
    }
  }

  public Research research(String model, String instructions, Object context, Supplier<Boolean> cancelled,
                           String searchContextSize, String reasoningEffort) {
    Map<String, Object> extra = new LinkedHashMap<>();
    extra.put("reasoning", Map.of("effort", reasoningEffort != null ? reasoningEffort : config.discoveryReasoningEffort()));
    extra.put("tools", List.of(Map.of("type", "web_search",
        "search_context_size", searchContextSize != null ? searchContextSize : "medium")));
    extra.put("include", List.of("web_search_call.results"));
    extra.put("max_output_tokens", 16000);
    ResponseResult result = response(model, instructions, context, extra, null, cancelled);
    JsonNode root = result.data().root();
    boolean searched = false;
    List<SourceInfo> sources = new ArrayList<>();
    if (root != null && root.path("output").isArray()) {
      for (JsonNode o : root.path("output")) {
        if ("web_search_call".equals(o.path("type").asString(null)) && "completed".equals(o.path("status").asString(null))) {
          searched = true;
        }
        if (o.path("results").isArray()) {
          for (JsonNode r : o.path("results")) {
            sources.add(new SourceInfo(r.path("url").asString(""), r.path("title").asString(null)));
          }
        }
        if (o.path("action").path("sources").isArray()) {
          for (JsonNode s : o.path("action").path("sources")) {
            sources.add(new SourceInfo(s.path("url").asString(""), s.path("title").asString(null)));
          }
        }
      }
    }
    if (!searched) {
      throw new AppError(502, "No completed web search was returned. No unsourced products were accepted.", "SEARCH_NOT_RUN");
    }
    for (JsonNode c : result.content()) {
      if (c.path("annotations").isArray()) {
        for (JsonNode a : c.path("annotations")) {
          if ("url_citation".equals(a.path("type").asString(null))) {
            sources.add(new SourceInfo(a.path("url").asString(""), a.path("title").asString(null)));
          }
        }
      }
    }
    List<SourceInfo> safe = new ArrayList<>();
    for (SourceInfo s : sources) {
      String url = Links.safeUrl(s.url);
      if (url != null) {
        String title = s.title != null && !s.title.isEmpty() ? s.title : URI.create(url).getHost();
        safe.add(new SourceInfo(url, title));
      }
    }
    Map<String, SourceInfo> dedup = new LinkedHashMap<>();
    for (SourceInfo s : safe) dedup.putIfAbsent(s.url, s);
    List<SourceInfo> out = new ArrayList<>(dedup.values());
    if (out.size() > 80) out = out.subList(0, 80);
    String text = result.text().length() > 40000 ? result.text().substring(0, 40000) : result.text();
    return new Research(text, out, null);
  }

  // Types used by provider code
  public interface ResearchResultAlias {}
}
