package com.fairbuy.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import com.fairbuy.ai.AIProvider;
import com.fairbuy.ai.DiscoveryResult;
import com.fairbuy.ai.IllustrationClassifier;
import com.fairbuy.ai.LiveAIProvider;
import com.fairbuy.ai.SellerSearchResult;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Settings;
import com.fairbuy.core.ChatMessage;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.DiscoveryRound;
import com.fairbuy.core.Feedback;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.Missing;
import com.fairbuy.core.Product;
import com.fairbuy.core.SellerSearch;
import com.fairbuy.core.Shopping;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingLocation;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.Validators;
import com.fairbuy.diagnostics.DiagnosticEvent;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.UsageStore;
import com.fairbuy.store.Store;

/** Session state transitions — port of backend/src/shopping-service.ts. */
public class ShoppingService {
  public final Store store;
  public final AIProvider ai;
  public final String mode;
  public final UsageStore usage;
  public final DiagnosticStore diagnostics;
  public final IllustrationClassifier illustrations;
  private final java.util.Map<String, Object> startup;

  public ShoppingService(Store store, AIProvider ai, String mode, UsageStore usage, Settings config,
                         DiagnosticStore diagnostics, IllustrationClassifier illustrations) {
    this.store = store;
    this.ai = ai;
    this.mode = mode;
    this.usage = usage;
    this.diagnostics = diagnostics;
    this.illustrations = illustrations;
    this.startup = SessionStartup.build(config, mode);
  }

  /**
   * Convenience wiring for tests/tools: builds diagnostics + illustration classifier from the
   * same settings (which carry FAIRBUY_MODE). Production uses the full constructor (AppConfig).
   */
  public ShoppingService(Store store, AIProvider ai, String mode, UsageStore usage, Settings config) {
    this(store, ai, mode, usage, config,
        new DiagnosticStore(store.jdbcTemplate()),
        new IllustrationClassifier(config, java.net.http.HttpClient.newHttpClient(),
            "https://api.cloudflare.com/client/v4/accounts/%s/ai/run/%s", usage));
  }

  public ShoppingSession create(String owner, ShoppingLocation location) {
    String now = Instant.now().toString();
    ShoppingSession session = new ShoppingSession();
    session.id = UUID.randomUUID().toString();
    session.version = 0;
    session.mode = mode;
    session.createdAt = now;
    session.updatedAt = now;
    session.stage = "ask";
    session.askSessionId = UUID.randomUUID().toString();
    session.configureSessionId = UUID.randomUUID().toString();
    session.config = ShoppingConfig.empty();
    session.initialConfig = null;
    session.ready = false;
    session.sellerSearch = null;
    if (location != null) {
      session.config.country = location.country;
      session.config.city = location.city;
      session.config.currency = location.currency != null ? location.currency : session.config.currency;
    }
    store.create(owner, session, startup);
    Logger.info("session.created", Logger.fields("sessionId", session.id, "mode", mode,
        "country", session.config.country, "currency", session.config.currency));
    return JsonUtils.deepCopy(session);
  }

  public ShoppingSession locate(String id, String owner, ShoppingLocation location, boolean onlyIfMissing) {
    ShoppingSession session = store.append(id, owner, s -> {
      idle(s);
      if (onlyIfMissing && s.config.country != null) return;
      s.config.country = location.country;
      s.config.city = location.city;
      s.config.currency = location.currency != null ? location.currency : s.config.currency;
      s.selectedProductId = null;
      s.sellerSearch = null;
      if ("buy".equals(s.stage)) s.stage = "configure";
    }, null);
    Logger.info("session.location.updated", Logger.fields("sessionId", id, "country", location.country,
        "currency", location.currency, "onlyIfMissing", onlyIfMissing));
    return session;
  }

  private void idle(ShoppingSession session) {
    if (!mode.equals(session.mode)) {
      throw new AppError(409, "This search belongs to a different deployment mode. Start a new search.");
    }
    DiscoveryRound latest = Shopping.latestRound(session);
    if (latest != null && ("queued".equals(latest.status) || "running".equals(latest.status))) {
      throw new AppError(409, "A search is already running. Wait for it to finish before making changes.", "SEARCH_BUSY");
    }
  }

  private DiscoveryContext context(ShoppingSession session) {
    return context(session, "feedback-interpretation");
  }

  private DiscoveryContext context(ShoppingSession session, String discoverySessionId) {
    DiscoveryContext ctx = new DiscoveryContext();
    ctx.sessionId = session.id;
    ctx.discoverySessionId = discoverySessionId;
    ctx.initialRequest = session.askMessages.stream()
        .filter(m -> "user".equals(m.role)).map(m -> m.content).findFirst().orElse("");
    ctx.initialConfig = session.initialConfig != null ? session.initialConfig : session.config;
    ctx.config = session.config;
    ctx.previousProducts = Shopping.allProducts(session);
    Set<String> discardedIds = new HashSet<>();
    for (Feedback f : session.feedback) if (f.productId != null) discardedIds.add(f.productId);
    ctx.discardedProducts = ctx.previousProducts.stream().filter(p -> discardedIds.contains(p.id)).toList();
    ctx.feedback = session.feedback;
    return JsonUtils.deepCopy(ctx);
  }

  private List<Product> retainedProducts(ShoppingSession session) {
    Set<String> discarded = new HashSet<>();
    for (Feedback f : session.feedback) if (f.productId != null) discarded.add(f.productId);
    DiscoveryRound latest = Shopping.latestRound(session);
    List<Product> retained = new ArrayList<>();
    if (latest != null) {
      for (Product p : latest.products) if (!discarded.contains(p.id)) retained.add(JsonUtils.deepCopy(p));
    }
    return retained;
  }

  private void queue(ShoppingSession session, String trigger, List<Product> retained) {
    idle(session);
    if (session.rounds.size() >= 12) {
      throw new AppError(429, "This search has reached its 12-round limit. Start a new search.");
    }
    if (!Shopping.isConfigReady(session.config)) {
      throw new AppError(400, "Set a product category, intended use and country before searching.");
    }
    if (session.initialConfig == null) session.initialConfig = JsonUtils.deepCopy(session.config);
    String id = UUID.randomUUID().toString();
    DiscoveryContext ctx = context(session, id);
    DiscoveryRound round = new DiscoveryRound();
    round.id = id;
    round.number = session.rounds.size() + 1;
    round.attempt = 0;
    round.trigger = trigger;
    round.status = "queued";
    round.createdAt = Instant.now().toString();
    round.startedAt = null;
    round.finishedAt = null;
    round.durationMs = null;
    round.products = retained;
    round.sources = new ArrayList<>();
    round.summary = "";
    round.error = null;
    round.activities = new ArrayList<>();
    round.context = ctx;
    round.ranking = retained.isEmpty() ? null : Shopping.rankProducts(retained, ctx);
    session.rounds.add(round);
    session.stage = "discovery";
    session.selectedProductId = null;
    session.sellerSearch = null;
  }

  public ShoppingSession message(String id, String owner, String phase, String message) {
    return usage.capture(id, phase, null, () -> messageWithUsage(id, owner, phase, message));
  }

  private ShoppingSession messageWithUsage(String id, String owner, String phase, String message) {
    ai.ensureConfigured();
    long started = System.currentTimeMillis();
    ShoppingSession base = store.get(id, owner);
    idle(base);
    if ("configure".equals(phase) && !base.ready) throw new AppError(409, "Finish the Ask conversation first.");
    List<ChatMessage> transcript = "ask".equals(phase) ? base.askMessages : base.configureMessages;
    if (transcript.size() >= 40) {
      throw new AppError(429, "Conversation limit reached. Review the configuration or start a new search.");
    }
    List<ChatMessage> sent = new ArrayList<>(transcript);
    sent.add(new ChatMessage("user", message));
    Validators.ConversationResult result = ai.converse(phase, sent, base.config);
    ShoppingSession session = store.append(id, owner, s -> {
      List<ChatMessage> messages = "ask".equals(phase) ? s.askMessages : s.configureMessages;
      messages.add(new ChatMessage("user", message));
      ChatMessage assistant = new ChatMessage("assistant", result.reply());
      if (result.question() != null) assistant.question = result.question();
      messages.add(assistant);
      s.config = result.config();
      s.ready = Shopping.isConfigReady(result.config())
          && ("configure".equals(phase) || result.ready() || Shopping.askRounds(s) >= Shopping.ASK_QUESTION_CAP);
      s.missing = new ArrayList<>(result.missing());
      s.selectedProductId = null;
      s.sellerSearch = null;
      s.stage = phase;
    }, base.version);
    Logger.info("session.message.completed", Logger.fields("sessionId", id, "phase", phase,
        "durationMs", System.currentTimeMillis() - started, "ready", session.ready));
    return session;
  }

  public ShoppingSession configure(String id, String owner, ShoppingConfig config) {
    ShoppingSession session = store.append(id, owner, s -> {
      idle(s);
      if (!s.ready) throw new AppError(409, "Finish Ask before editing the configuration.");
      s.config = JsonUtils.deepCopy(config);
      s.stage = "configure";
      s.selectedProductId = null;
      s.sellerSearch = null;
    }, null);
    Logger.info("session.configure.saved", Logger.fields("sessionId", id,
        "requirements", config.requirements.size(), "budgetMax", config.budgetMax, "country", config.country));
    return session;
  }

  public ShoppingSession discover(String id, String owner) {
    ai.ensureConfigured();
    ShoppingSession session = store.append(id, owner, s -> {
      if (!mode.equals(s.mode)) throw new AppError(409, "Start a new search after changing the deployment mode.");
      if (!s.ready) throw new AppError(409, "Finish Ask and review Configure before searching.");
      DiscoveryRound last = Shopping.latestRound(s);
      if (last != null && ("queued".equals(last.status) || "running".equals(last.status))) return;
      queue(s, s.rounds.isEmpty() ? "configure" : "refresh", List.of());
    }, null);
    DiscoveryRound latest = Shopping.latestRound(session);
    Logger.info("discovery.request.accepted", Logger.fields("sessionId", id,
        "round", latest == null ? null : latest.number, "status", latest == null ? null : latest.status));
    return session;
  }

  public ShoppingSession learn(String id, String owner, Validators.LearnInput input) {
    return usage.capture(id, "learn", null, () -> learnWithUsage(id, owner, input));
  }

  private ShoppingSession learnWithUsage(String id, String owner, Validators.LearnInput input) {
    ai.ensureConfigured();
    long started = System.currentTimeMillis();
    ShoppingSession base = store.get(id, owner);
    idle(base);
    if (base.rounds.isEmpty()) throw new AppError(409, "Discover some products before adding feedback.");
    if (base.feedback.size() >= 30 || base.rounds.size() >= 12) {
      throw new AppError(429, "Feedback limit reached. Start a new search.");
    }
    Product product = null;
    if (input.productId() != null) {
      for (Product p : Shopping.activeProducts(base)) {
        if (p.id.equals(input.productId())) { product = p; break; }
      }
      if (product == null) throw new AppError(400, "Choose a product from the current shortlist.");
    }
    Validators.LearnedResult learned = ai.learn(context(base), input.reason(), product);
    Product chosen = product;
    ShoppingSession session = store.append(id, owner, s -> {
      Feedback feedback = new Feedback();
      feedback.id = UUID.randomUUID().toString();
      feedback.productId = chosen != null ? chosen.id : null;
      feedback.productName = chosen != null ? chosen.name : null;
      feedback.reason = input.reason();
      feedback.at = Instant.now().toString();
      feedback.learned = JsonUtils.deepCopy(learned.requirements());
      s.feedback.add(feedback);
      queue(s, "learn", retainedProducts(s));
    }, base.version);
    Logger.info("session.feedback.learned", Logger.fields("sessionId", id,
        "durationMs", System.currentTimeMillis() - started, "productId", input.productId()));
    return session;
  }

  public ShoppingSession undo(String id, String owner, String feedbackId) {
    ai.ensureConfigured();
    ShoppingSession session = store.append(id, owner, s -> {
      idle(s);
      boolean exists = s.feedback.stream().anyMatch(f -> f.id.equals(feedbackId));
      if (!exists) throw new AppError(404, "Feedback not found.");
      if (s.rounds.size() >= 12) throw new AppError(429, "Round limit reached. Start a new search.");
      s.feedback.removeIf(f -> f.id.equals(feedbackId));
      queue(s, "learn", retainedProducts(s));
    }, null);
    Logger.info("session.feedback.removed", Logger.fields("sessionId", id, "feedbackId", feedbackId));
    return session;
  }

  public ShoppingSession select(String id, String owner, String productId) {
    ShoppingSession session = store.append(id, owner, s -> {
      idle(s);
      DiscoveryRound latest = Shopping.latestRound(s);
      if (latest == null || !JsonUtils.write(latest.context.config).equals(JsonUtils.write(s.config))) {
        throw new AppError(409, "Your brief changed. Refresh discovery before choosing a product.");
      }
      var ranking = Shopping.rankProducts(latest.products, latest.context);
      Set<String> rankedIds = new HashSet<>();
      for (var r : ranking.ranked) rankedIds.add(r.offerId);
      boolean eligible = Shopping.activeProducts(s).stream()
          .anyMatch(p -> p.id.equals(productId) && p.offers.stream().anyMatch(o -> rankedIds.contains(o.id)));
      if (!eligible) throw new AppError(400, "This product is not eligible in the current shortlist.");
      if (s.sellerSearch == null || !productId.equals(s.sellerSearch.productId)) s.sellerSearch = null;
      s.selectedProductId = productId;
      s.stage = "buy";
    }, null);
    Logger.info("session.product.selected", Logger.fields("sessionId", id, "productId", productId));
    return session;
  }

  public ShoppingSession findSellers(String id, String owner, String productId) {
    ai.ensureConfigured();
    boolean[] queued = {false};
    ShoppingSession session = store.append(id, owner, s -> {
      idle(s);
      if (!"buy".equals(s.stage) || !productId.equals(s.selectedProductId)) {
        throw new AppError(409, "Choose this product in Buy before looking for more sellers.");
      }
      Product product = Shopping.activeProducts(s).stream()
          .filter(p -> p.id.equals(productId)).findFirst().orElse(null);
      if (product == null) throw new AppError(400, "This product is not in the current shortlist.");
      SellerSearch existing = s.sellerSearch;
      if (existing != null && productId.equals(existing.productId) && !"failed".equals(existing.status)) return;
      String now = Instant.now().toString();
      SellerSearch search = new SellerSearch();
      search.id = UUID.randomUUID().toString();
      search.productId = productId;
      search.productName = product.name;
      search.attempt = 0;
      search.status = "queued";
      search.createdAt = now;
      search.startedAt = null;
      search.finishedAt = null;
      search.durationMs = null;
      search.offers = new ArrayList<>();
      search.sources = new ArrayList<>();
      search.summary = "";
      search.error = null;
      search.activities = new ArrayList<>();
      s.sellerSearch = search;
      queued[0] = true;
    }, null);
    if (queued[0]) {
      Logger.info("seller_search.queued", Logger.fields("sessionId", id, "productId", productId,
          "searchId", session.sellerSearch.id));
    }
    return session;
  }

  public ShoppingSession explainMissing(String id, String owner, String query) {
    // Compute from a ranking-current copy, then append atomically (still idle-checked inside append).
    ShoppingSession base = store.get(id, owner);
    idle(base);
    if (Shopping.latestRound(base) == null) throw new AppError(409, "Start a discovery search first.");
    ShoppingSession copy = JsonUtils.deepCopy(base);
    Shopping.withCurrentRankings(copy);
    var explanation = Missing.explainMissing(copy, query);
    return store.append(id, owner, s -> {
      idle(s);
      DiscoveryRound round = Shopping.latestRound(s);
      if (round == null) throw new AppError(409, "Start a discovery search first.");
      var entry = JsonUtils.deepCopy(explanation);
      entry.at = Instant.now().toString();
      List<com.fairbuy.core.MissingExplanation> questions = new ArrayList<>(
          round.missingQuestions != null ? round.missingQuestions : List.of());
      questions.add(entry);
      while (questions.size() > Shopping.MAX_MISSING_QUESTIONS) questions.remove(0);
      round.missingQuestions = questions;
    }, null);
  }

  public ShoppingSession navigate(String id, String owner, String stage) {
    ShoppingSession session = store.append(id, owner, s -> {
      idle(s);
      if ("configure".equals(stage) && !s.ready) throw new AppError(409, "Finish Ask first.");
      if ("discovery".equals(stage) && s.rounds.isEmpty()) throw new AppError(409, "Start a discovery search first.");
      if ("buy".equals(stage) && (s.selectedProductId == null
          || Shopping.activeProducts(s).stream().noneMatch(p -> p.id.equals(s.selectedProductId)))) {
        throw new AppError(409, "Choose a product first.");
      }
      s.stage = stage;
    }, null);
    Logger.info("session.stage.changed", Logger.fields("sessionId", id, "stage", stage));
    return session;
  }

  // ---- worker jobs ----

  public void runJob(Store.Job job) {
    String kind = job.kind() != null ? job.kind() : "discovery";
    diagnostics.capture(new DiagnosticEvent.Scope(UUID.randomUUID().toString(), "server", job.sessionId(), job.id(), null),
        () -> usage.capture(job.sessionId(), "seller_search".equals(kind) ? "buy" : "discovery", job.id(), () -> {
          if ("seller_search".equals(kind)) runSellerSearch(job);
          else runDiscoveryJob(job);
          return null;
        }), false);
  }

  private void runDiscoveryJob(Store.Job job) {
    long jobStarted = System.currentTimeMillis();
    DiscoveryContext[] contextHolder = {null};
    try {
      store.append(job.sessionId(), null, s -> {
        DiscoveryRound round = s.rounds.stream().filter(r -> r.id.equals(job.id())).findFirst().orElse(null);
        if (round == null || !("queued".equals(round.status) || "running".equals(round.status))
            || round.attempt > job.attempts()) return;
        if (!mode.equals(s.mode) || job.attempts() > 2) {
          finishRound(round, "failed", !mode.equals(s.mode)
              ? "Deployment mode changed. Start a new search." : "Search interrupted twice. Please retry.");
          return;
        }
        round.status = "running";
        round.attempt = job.attempts();
        if (round.startedAt == null) round.startedAt = Instant.now().toString();
        contextHolder[0] = JsonUtils.deepCopy(round.context);
      }, null);
      if (contextHolder[0] == null) {
        store.finish(job);
        Logger.info("discovery.job.skipped", Logger.fields("sessionId", job.sessionId(), "roundId", job.id(), "attempts", job.attempts()));
        return;
      }
      DiscoveryContext activeContext = contextHolder[0];
      Logger.info("discovery.job.started", Logger.fields("sessionId", job.sessionId(), "roundId", job.id(),
          "attempt", job.attempts(), "previousProducts", activeContext.previousProducts.size(),
          "discardedProducts", activeContext.discardedProducts.size(), "feedback", activeContext.feedback.size()));

      Consumer<DiscoveryResult> save = result -> saveDiscoveryProgress(job, activeContext, result, false);
      Consumer<String> activity = message -> appendActivity(job, false, message);
      DiscoveryResult result = ai.discover(activeContext, save, activity, null);
      saveDiscoveryProgress(job, activeContext, result, true);
      Logger.info("discovery.job.completed", Logger.fields("sessionId", job.sessionId(), "roundId", job.id(),
          "durationMs", System.currentTimeMillis() - jobStarted, "products", result.products.size(),
          "sources", result.sources.size()));
    } catch (RuntimeException error) {
      Logger.error("discovery.job.failed", Logger.fields("sessionId", job.sessionId(), "roundId", job.id(),
          "attempt", job.attempts(), "durationMs", System.currentTimeMillis() - jobStarted,
          "code", error instanceof AppError ae ? ae.code : "UNEXPECTED", "message", AppError.publicError(error)));
      try {
        store.append(job.sessionId(), null, s -> {
          DiscoveryRound round = s.rounds.stream().filter(r -> r.id.equals(job.id())).findFirst().orElse(null);
          if (round != null && round.attempt == job.attempts()
              && ("queued".equals(round.status) || "running".equals(round.status))) {
            finishRound(round, "failed", AppError.publicError(error));
          }
        }, null);
      } catch (RuntimeException saveError) {
        if (!(saveError instanceof AppError ae && ae.status == 404)) throw saveError;
      }
    }
    store.finish(job);
  }

  private void saveDiscoveryProgress(Store.Job job, DiscoveryContext context, DiscoveryResult result, boolean complete) {
    long saveStarted = System.currentTimeMillis();
    List<Product> enriched = illustrations.enrich(job.sessionId(), result.products,
        context.config.category != null ? context.config.category : "");
    DiscoveryResult enrichedResult = new DiscoveryResult(enriched, result.sources, result.summary);
    enrichedResult.dropped = result.dropped;
    store.append(job.sessionId(), null, s -> {
      DiscoveryRound round = s.rounds.stream().filter(r -> r.id.equals(job.id())).findFirst().orElse(null);
      if (round == null || !"running".equals(round.status) || round.attempt != job.attempts()) return;
      Set<String> discarded = new HashSet<>();
      for (Product p : round.context.discardedProducts) discarded.add(p.id);
      DiscoveryResult merged = LiveAIProvider.mergeDiscoveryResults(
          new DiscoveryResult(round.products, round.sources, round.summary), enrichedResult);
      // mergeDiscoveryResults takes dropped from its arguments' holders; round dropped lives on the round.
      if (round.dropped != null || merged.dropped != null) {
        DiscoveryResult currentWithDropped = new DiscoveryResult(round.products, round.sources, round.summary);
        currentWithDropped.dropped = round.dropped;
        merged = LiveAIProvider.mergeDiscoveryResults(currentWithDropped, enrichedResult);
      }
      round.products = merged.products.stream().filter(p -> !discarded.contains(p.id)).toList();
      round.sources = merged.sources;
      round.summary = merged.summary;
      round.dropped = merged.dropped;
      round.ranking = Shopping.rankProducts(round.products, round.context);
      if (complete) finishRound(round, "complete", null);
    }, null);
    Logger.info("discovery.progress.saved", Logger.fields("sessionId", job.sessionId(), "roundId", job.id(),
        "complete", complete, "durationMs", System.currentTimeMillis() - saveStarted,
        "products", result.products.size(), "sources", result.sources.size()));
  }

  private void appendActivity(Store.Job job, boolean sellerSearch, String message) {
    store.append(job.sessionId(), null, s -> {
      String text = message.trim();
      if (text.length() > 500) text = text.substring(0, 500);
      if (text.isEmpty()) return;
      if (sellerSearch) {
        SellerSearch search = s.sellerSearch;
        if (search == null || !search.id.equals(job.id()) || !"running".equals(search.status)
            || search.attempt != job.attempts()) return;
        var activities = search.activities != null ? search.activities : new ArrayList<com.fairbuy.core.DiscoveryActivity>();
        if (!activities.isEmpty() && activities.get(activities.size() - 1).message.equals(text)) return;
        activities.add(new com.fairbuy.core.DiscoveryActivity(text, Instant.now().toString()));
        while (activities.size() > Shopping.MAX_DISCOVERY_ACTIVITIES) activities.remove(0);
        search.activities = activities;
      } else {
        DiscoveryRound round = s.rounds.stream().filter(r -> r.id.equals(job.id())).findFirst().orElse(null);
        if (round == null || !"running".equals(round.status) || round.attempt != job.attempts()) return;
        var activities = round.activities != null ? round.activities : new ArrayList<com.fairbuy.core.DiscoveryActivity>();
        if (!activities.isEmpty() && activities.get(activities.size() - 1).message.equals(text)) return;
        activities.add(new com.fairbuy.core.DiscoveryActivity(text, Instant.now().toString()));
        while (activities.size() > Shopping.MAX_DISCOVERY_ACTIVITIES) activities.remove(0);
        round.activities = activities;
      }
    }, null);
  }

  private void runSellerSearch(Store.Job job) {
    long started = System.currentTimeMillis();
    Product[] productHolder = {null};
    DiscoveryContext[] contextHolder = {null};
    try {
      store.append(job.sessionId(), null, s -> {
        SellerSearch search = s.sellerSearch;
        if (search == null || !search.id.equals(job.id())
            || !("queued".equals(search.status) || "running".equals(search.status))
            || search.attempt > job.attempts()) return;
        if (!mode.equals(s.mode) || job.attempts() > 2) {
          finishSellerSearch(search, "failed", !mode.equals(s.mode)
              ? "Deployment mode changed. Start a new search." : "Seller search interrupted twice. Please retry.");
          return;
        }
        Product product = Shopping.allProducts(s).stream()
            .filter(p -> p.id.equals(search.productId)).findFirst().orElse(null);
        if (product == null) {
          finishSellerSearch(search, "failed", "This product is no longer in your shortlist.");
          return;
        }
        search.status = "running";
        search.attempt = job.attempts();
        if (search.startedAt == null) search.startedAt = Instant.now().toString();
        productHolder[0] = JsonUtils.deepCopy(product);
        contextHolder[0] = context(s, search.id);
      }, null);
      if (productHolder[0] == null || contextHolder[0] == null) {
        store.finish(job);
        Logger.info("seller_search.job.skipped", Logger.fields("sessionId", job.sessionId(), "searchId", job.id()));
        return;
      }
      Product activeProduct = productHolder[0];
      DiscoveryContext activeContext = contextHolder[0];
      Logger.info("seller_search.job.started", Logger.fields("sessionId", job.sessionId(), "searchId", job.id(),
          "attempt", job.attempts(), "productId", activeProduct.id, "country", activeContext.config.country,
          "knownOffers", activeProduct.offers.size()));

      Consumer<SellerSearchResult> save = result -> saveSellerProgress(job, result, false);
      Consumer<String> activity = message -> appendActivity(job, true, message);
      SellerSearchResult result = ai.findSellers(activeContext, activeProduct, save, activity, null);
      saveSellerProgress(job, result, true);
      Logger.info("seller_search.job.completed", Logger.fields("sessionId", job.sessionId(), "searchId", job.id(),
          "productId", activeProduct.id, "durationMs", System.currentTimeMillis() - started,
          "offers", result.offers.size(), "sources", result.sources.size()));
    } catch (RuntimeException error) {
      Logger.error("seller_search.job.failed", Logger.fields("sessionId", job.sessionId(), "searchId", job.id(),
          "attempt", job.attempts(), "durationMs", System.currentTimeMillis() - started,
          "code", error instanceof AppError ae ? ae.code : "UNEXPECTED", "message", AppError.publicError(error)));
      try {
        store.append(job.sessionId(), null, s -> {
          SellerSearch search = s.sellerSearch;
          if (search != null && search.id.equals(job.id()) && search.attempt == job.attempts()
              && ("queued".equals(search.status) || "running".equals(search.status))) {
            finishSellerSearch(search, "failed", AppError.publicError(error));
          }
        }, null);
      } catch (RuntimeException saveError) {
        if (!(saveError instanceof AppError ae && ae.status == 404)) throw saveError;
      }
    }
    store.finish(job);
  }

  private void saveSellerProgress(Store.Job job, SellerSearchResult result, boolean complete) {
    store.append(job.sessionId(), null, s -> {
      SellerSearch search = s.sellerSearch;
      if (search == null || !search.id.equals(job.id()) || !"running".equals(search.status)
          || search.attempt != job.attempts()) return;
      SellerSearchResult current = new SellerSearchResult(search.offers, search.sources, search.summary);
      SellerSearchResult merged = LiveAIProvider.mergeSellerSearchResults(current, result);
      search.offers = merged.offers;
      search.sources = merged.sources;
      search.summary = merged.summary;
      if (complete) finishSellerSearch(search, "complete", null);
    }, null);
  }

  private void finishSellerSearch(SellerSearch search, String status, String error) {
    Instant now = Instant.now();
    search.status = status;
    search.error = error;
    search.finishedAt = now.toString();
    String from = search.startedAt != null ? search.startedAt : search.createdAt;
    search.durationMs = Math.max(0, now.toEpochMilli() - Instant.parse(from).toEpochMilli());
  }

  private void finishRound(DiscoveryRound round, String status, String error) {
    Instant now = Instant.now();
    round.status = status;
    round.error = error;
    round.finishedAt = now.toString();
    String from = round.startedAt != null ? round.startedAt : round.createdAt;
    round.durationMs = Math.max(0, now.toEpochMilli() - Instant.parse(from).toEpochMilli());
  }
}
