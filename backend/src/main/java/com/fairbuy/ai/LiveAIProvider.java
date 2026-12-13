package com.fairbuy.ai;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Settings;
import com.fairbuy.core.ChatMessage;
import com.fairbuy.core.Currencies;
import com.fairbuy.core.DiscoveryContext;
import com.fairbuy.core.DroppedOffer;
import com.fairbuy.core.Evidence;
import com.fairbuy.core.Field;
import com.fairbuy.core.FinalPrice;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.AttrValue;
import com.fairbuy.core.Offer;
import com.fairbuy.core.Product;
import com.fairbuy.core.Shopping;
import com.fairbuy.core.Requirement;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.SourceInfo;
import com.fairbuy.core.Sources;
import com.fairbuy.core.Sources.SourcePlan;
import com.fairbuy.core.Validators;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.DiagnosticEvent;
import com.fairbuy.diagnostics.UsageStore;
import com.fairbuy.images.ImageProxyService;
import com.fairbuy.images.Links;
import com.fairbuy.images.OfferVerification;
import com.fairbuy.images.PinnedFetcher;
import com.fairbuy.images.PinnedHttpFetcher;
import com.fairbuy.images.ProductImages;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Live Meta/Brave provider — port of backend/src/ai/provider.ts. */
public class LiveAIProvider implements AIProvider {
  public static final long DISCOVERY_TIMEOUT_MS = 5 * 60 * 1000;
  public static final long SELLER_SEARCH_TIMEOUT_MS = 2 * 60 * 1000;
  public static final int MAX_SELLER_OFFERS = 8;

  @FunctionalInterface
  public interface ImageFinder {
    String find(Product product, String preferredImage, Supplier<Boolean> cancelled);
  }

  @FunctionalInterface
  public interface CatalogLoader {
    List<com.fairbuy.core.SourceEntry> effective();
  }

  public static final CatalogLoader EMPTY_CATALOG_LOADER = List::of;

  public record DiscoveryPolicy(int elapsedSeconds, double minimumSoftMatch, String matchStrategy, int researchTarget) {}

  private final Settings config;
  private final MetaClient client;
  private final ImageFinder imageFinder;
  private final CatalogLoader catalog;
  private final OfferVerification.PageReader pageReader;
  private final DiagnosticStore diagnostics;
  private final HttpClient httpClient;
  private final String braveBaseUrl;
  private final ExecutorService imageExec = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "fairbuy-discovery-images");
    t.setDaemon(true);
    return t;
  });

  public LiveAIProvider(Settings config) {
    this(config, new MetaClient(config), defaultImages()::findSellerImage,
        EMPTY_CATALOG_LOADER, defaultImages()::readPage,
        null, HttpClient.newHttpClient(), "https://api.search.brave.com/res/v1/web/search");
  }

  private static ProductImages defaultImages() {
    PinnedFetcher shared = new PinnedHttpFetcher();
    return new ProductImages(shared, new ImageProxyService(shared));
  }

  public LiveAIProvider(Settings config, MetaClient client, ImageFinder imageFinder, CatalogLoader catalog,
                        OfferVerification.PageReader pageReader, DiagnosticStore diagnostics,
                        HttpClient httpClient, String braveBaseUrl) {
    this.config = config;
    this.client = client;
    this.imageFinder = imageFinder;
    this.catalog = catalog;
    this.pageReader = pageReader;
    this.diagnostics = diagnostics;
    this.httpClient = httpClient == null ? HttpClient.newHttpClient() : httpClient;
    this.braveBaseUrl = braveBaseUrl == null ? "https://api.search.brave.com/res/v1/web/search" : braveBaseUrl;
  }

  public LiveAIProvider(Settings config, MetaClient client, ImageFinder imageFinder, CatalogLoader catalog,
                        OfferVerification.PageReader pageReader, DiagnosticStore diagnostics) {
    this(config, client, imageFinder, catalog, pageReader, diagnostics, HttpClient.newHttpClient(), null);
  }

  @Override public void ensureConfigured() { client.ensureConfigured(); }

  @Override
  public Validators.ConversationResult converse(String phase, List<ChatMessage> messages, ShoppingConfig config) {
    JsonNode input = JsonUtils.MAPPER.createObjectNode();
    ((ObjectNode) input).put("phase", phase);
    ((ObjectNode) input).set("currentConfig", JsonUtils.MAPPER.valueToTree(config));
    ((ObjectNode) input).set("conversation", JsonUtils.MAPPER.valueToTree(messages));
    JsonNode result = client.structured(
        "ask".equals(phase) ? this.config.askModel() : this.config.configureModel(),
        "ask".equals(phase) ? Prompts.ASK_PROMPT : Prompts.CONFIGURE_PROMPT,
        input, Schemas.conversation(),
        Map.of("reasoning", Map.of("effort",
            "ask".equals(phase) ? this.config.askReasoningEffort() : this.config.configureReasoningEffort())),
        null, null);
    return Validators.conversationResult(result);
  }

  @Override
  public Validators.LearnedResult learn(DiscoveryContext context, String reason, Product product) {
    Map<String, Object> input = new LinkedHashMap<>();
    input.put("context", context);
    input.put("feedback", reason);
    input.put("product", product);
    JsonNode result = client.structured(config.configureModel(), Prompts.LEARN_PROMPT, input,
        Schemas.learned(), Map.of("reasoning", Map.of("effort", config.configureReasoningEffort())), null, null);
    return Validators.learnedResult(result);
  }

  // ---- static extraction/normalization (port) ----

  public static String productId(String name) { return DemoAIProvider.productId(name); }

  private static final Set<String> AMBIGUOUS_CURRENCY_CODES = Set.of(
      "ALL", "AMD", "BAM", "BOB", "CUP", "GEL", "MAD", "MOP", "PEN", "SOS", "TOP", "TRY");

  public static String quotedCurrency(String quote) {
    Set<String> codes = new LinkedHashSet<>();
    Matcher m = Pattern.compile("\\b([A-Z]{3})\\s?\\d|\\d[\\d.,']*\\s?([A-Z]{3})\\b").matcher(quote);
    while (m.find()) {
      String code = m.group(1) != null ? m.group(1) : m.group(2);
      if (code != null && Currencies.isSupported(code) && !AMBIGUOUS_CURRENCY_CODES.contains(code)) codes.add(code);
    }
    return codes.size() == 1 ? codes.iterator().next() : null;
  }

  private static final Pattern INTERNAL_NOTE = Pattern.compile(
      "\\b(?:image ?url|imageurl|left null|is null|json|schema)\\b", Pattern.CASE_INSENSITIVE);

  public static String sha20(String value) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8))).substring(0, 20);
    } catch (Exception e) { throw new IllegalStateException(e); }
  }

  public static DiscoveryResult normalizeExtraction(Validators.Extraction extracted, MetaClient.Research research,
      DiscoveryContext context) {
    return normalizeExtraction(extracted, research, context, null, Map.of());
  }

  public static DiscoveryResult normalizeExtraction(Validators.Extraction extracted, MetaClient.Research research,
      DiscoveryContext context, SourcePlan plan, Map<String, Object> markets) {
    if (plan == null) plan = Sources.sourcePlan(Shopping.effectiveConfig(context));
    Set<String> allowed = new HashSet<>();
    List<String> sourceUrls = new ArrayList<>();
    for (SourceInfo s : research.sources()) { allowed.add(s.url); sourceUrls.add(s.url); }
    Set<String> discarded = new HashSet<>();
    for (Product p : context.discardedProducts) discarded.add(p.id);
    String now = java.time.Instant.now().toString();
    int rejected = 0, rejectedImages = 0, rejectedNonSeller = 0;
    List<DroppedOffer> dropped = new ArrayList<>();
    List<Product> products = new ArrayList<>();
    for (Validators.ExtractedProduct raw : extracted.products()) {
      String id = productId(raw.name());
      if (discarded.contains(id)) {
        dropped.add(new DroppedOffer("previously_discarded", raw.name(), null, null));
        continue;
      }
      String extractedImage = Links.safeImageUrl(raw.imageUrl(), sourceUrls);
      if (raw.imageUrl() != null && extractedImage == null) rejectedImages++;
      List<Offer> offers = new ArrayList<>();
      for (Validators.ExtractedOffer rawOffer : raw.offers()) {
        String url = Links.safeUrl(rawOffer.url());
        if (url == null || !allowed.contains(url)) {
          rejected++;
          dropped.add(new DroppedOffer("url_not_in_sources", raw.name(), rawOffer.seller(),
              url != null ? Sources.hostOf(url) : null));
          continue;
        }
        if (rawOffer.quote() == null || rawOffer.quote().isBlank() || !research.text().contains(rawOffer.quote())) {
          rejected++;
          dropped.add(new DroppedOffer("quote_not_grounded", raw.name(), rawOffer.seller(), Sources.hostOf(url)));
          continue;
        }
        if (Sources.isNonSellerHost(url, plan)) {
          rejectedNonSeller++;
          dropped.add(new DroppedOffer("not_a_seller", raw.name(), rawOffer.seller(), Sources.hostOf(url)));
          continue;
        }
        Evidence evidence = new Evidence("url", url, rawOffer.quote(), now);
        Map<String, Field<AttrValue>> attributes = new LinkedHashMap<>();
        for (Validators.ExtractedAttribute attr : rawOffer.attributes()) {
          if (attr.quote() == null || attr.quote().isBlank() || !research.text().contains(attr.quote())) continue;
          AttrValue value = null;
          if (attr.number() != null) value = new AttrValue.NumberVal(attr.number(), attr.unit() != null ? attr.unit() : "");
          else if (attr.bool() != null) value = new AttrValue.BoolVal(attr.bool());
          else if (attr.text() != null) value = new AttrValue.TextVal(attr.text());
          if (value != null) {
            attributes.put(attr.key(), Field.sellerClaim(value,
                List.of(new Evidence("url", url, attr.quote(), now))));
          }
        }
        Set<String> missingSet = new LinkedHashSet<>(rawOffer.missing());
        if (rawOffer.price() == null) missingSet.add("Final listed price");
        if ("unknown".equals(rawOffer.availability())) missingSet.add("Availability");
        Offer offer = new Offer();
        offer.schemaVersion = 1;
        offer.id = sha20(url);
        offer.category = context.config.category != null ? context.config.category : "products";
        offer.mode = "live";
        offer.provenanceUrl = url;
        offer.fetchedAt = now;
        offer.title = raw.name();
        offer.seller = rawOffer.seller();
        offer.availability = rawOffer.availability();
        offer.condition = "unknown".equals(rawOffer.condition()) ? Field.unknown()
            : Field.sellerClaim(rawOffer.condition(), List.of(evidence));
        String priceCurrency = rawOffer.currency();
        if (rawOffer.price() != null) {
          String quoted = quotedCurrency(rawOffer.quote());
          if (quoted != null) priceCurrency = quoted;
        }
        offer.price = new FinalPrice(priceCurrency,
            rawOffer.price() == null ? null : Math.round(rawOffer.price() * 100));
        offer.attributes = attributes;
        offer.missing = new ArrayList<>(missingSet);
        offer.evidence = List.of(evidence);
        offer.sellerMarket = Sources.sellerMarketFor(url, markets);
        offers.add(offer);
      }
      String fallbackImage = null;
      if (research.images() != null) {
        for (Offer o : offers) {
          String candidate = research.images().get(o.provenanceUrl);
          if (candidate != null) { fallbackImage = candidate; break; }
        }
      }
      String imageUrl = extractedImage != null ? extractedImage : Links.safeImageUrl(fallbackImage, sourceUrls);
      if (!offers.isEmpty()) {
        Product product = new Product();
        product.id = id;
        product.name = raw.name();
        product.summary = raw.summary();
        product.why = raw.why();
        product.tradeoffs = raw.tradeoffs().stream().filter(t -> !INTERNAL_NOTE.matcher(t).find()).toList();
        product.imageUrl = imageUrl;
        product.offers = offers;
        products.add(product);
      }
    }
    Map<String, Product> unique = new LinkedHashMap<>();
    for (Product product : products) {
      Product existing = unique.get(product.id);
      if (existing != null) {
        Map<String, Offer> byId = new LinkedHashMap<>();
        for (Offer o : existing.offers) byId.put(o.id, o);
        for (Offer o : product.offers) byId.put(o.id, o);
        existing.offers = new ArrayList<>(byId.values());
        dropped.add(new DroppedOffer("duplicate", product.name, null, null));
      } else {
        unique.put(product.id, product);
      }
    }
    String summary = extracted.summary()
        + (rejected > 0 ? " " + rejected + " offer(s) were rejected because their URL or evidence could not be grounded in this search." : "")
        + (rejectedImages > 0 ? " " + rejectedImages + " image(s) were rejected because they were not hosted on a returned official source." : "")
        + (rejectedNonSeller > 0 ? " " + rejectedNonSeller + " offer(s) were rejected because a specification, review or comparison page is not a seller." : "");
    DiscoveryResult result = new DiscoveryResult(new ArrayList<>(unique.values()), research.sources(), summary);
    result.dropped = dropped.size() > Shopping.MAX_DROPPED ? dropped.subList(0, Shopping.MAX_DROPPED) : dropped;
    return result;
  }

  public static DiscoveryResult mergeDiscoveryResults(DiscoveryResult current, DiscoveryResult incoming) {
    Map<String, Product> products = new LinkedHashMap<>();
    for (Product p : current.products) products.put(p.id, p);
    for (Product product : incoming.products) {
      Product existing = products.get(product.id);
      Product merged = new Product();
      merged.id = product.id;
      merged.name = product.name;
      merged.summary = product.summary;
      merged.why = product.why;
      merged.tradeoffs = product.tradeoffs;
      merged.illustration = product.illustration != null ? product.illustration
          : existing != null ? existing.illustration : null;
      merged.imageUrl = product.imageUrl != null ? product.imageUrl
          : existing != null ? existing.imageUrl : null;
      Map<String, Offer> offersById = new LinkedHashMap<>();
      if (existing != null) for (Offer o : existing.offers) offersById.put(o.id, o);
      for (Offer o : product.offers) offersById.put(o.id, o);
      merged.offers = new ArrayList<>(offersById.values());
      products.put(product.id, merged);
    }
    Map<String, DroppedOffer> droppedByKey = new LinkedHashMap<>();
    List<DroppedOffer> allDropped = new ArrayList<>();
    if (current.dropped != null) allDropped.addAll(current.dropped);
    if (incoming.dropped != null) allDropped.addAll(incoming.dropped);
    for (DroppedOffer d : allDropped) {
      droppedByKey.put(d.reason + "|" + d.product + "|" + d.seller + "|" + d.host, d);
    }
    List<DroppedOffer> dropped = new ArrayList<>(droppedByKey.values());
    if (dropped.size() > Shopping.MAX_DROPPED) dropped = dropped.subList(0, Shopping.MAX_DROPPED);
    Map<String, SourceInfo> sources = new LinkedHashMap<>();
    for (SourceInfo s : current.sources) sources.put(s.url, s);
    for (SourceInfo s : incoming.sources) sources.put(s.url, s);
    DiscoveryResult result = new DiscoveryResult(new ArrayList<>(products.values()),
        new ArrayList<>(sources.values()),
        incoming.summary != null && !incoming.summary.isEmpty() ? incoming.summary : current.summary);
    result.dropped = dropped;
    return result;
  }

  public static SellerSearchResult mergeSellerSearchResults(SellerSearchResult current, SellerSearchResult incoming) {
    Map<String, Offer> offers = new LinkedHashMap<>();
    for (Offer o : current.offers) offers.put(o.id, o);
    for (Offer offer : incoming.offers) {
      Offer duplicate = null;
      for (Offer existing : offers.values()) {
        if (existing.id.equals(offer.id) || sellerName(existing.seller).equals(sellerName(offer.seller))) {
          duplicate = existing;
          break;
        }
      }
      if (duplicate != null && !duplicate.id.equals(offer.id)) offers.remove(duplicate.id);
      offers.put(offer.id, offer);
    }
    Map<String, DroppedOffer> droppedByKey = new LinkedHashMap<>();
    List<DroppedOffer> allDropped = new ArrayList<>();
    if (current.dropped != null) allDropped.addAll(current.dropped);
    if (incoming.dropped != null) allDropped.addAll(incoming.dropped);
    for (DroppedOffer d : allDropped) {
      droppedByKey.put(d.reason + "|" + d.product + "|" + d.seller + "|" + d.host, d);
    }
    List<DroppedOffer> dropped = new ArrayList<>(droppedByKey.values());
    if (dropped.size() > Shopping.MAX_DROPPED) dropped = dropped.subList(0, Shopping.MAX_DROPPED);
    Map<String, SourceInfo> sources = new LinkedHashMap<>();
    for (SourceInfo s : current.sources) sources.put(s.url, s);
    for (SourceInfo s : incoming.sources) sources.put(s.url, s);
    List<Offer> offerList = new ArrayList<>(offers.values());
    if (offerList.size() > MAX_SELLER_OFFERS) offerList = offerList.subList(0, MAX_SELLER_OFFERS);
    SellerSearchResult result = new SellerSearchResult(offerList, new ArrayList<>(sources.values()),
        incoming.summary != null && !incoming.summary.isEmpty() ? incoming.summary : current.summary);
    result.dropped = dropped;
    return result;
  }

  public static String sellerName(String value) {
    String n = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKD).replaceAll("\\p{M}+", "");
    return n.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", " ").trim();
  }

  public static SellerSearchResult normalizeSellerOffers(List<Validators.ExtractedOffer> rawOffers,
      MetaClient.Research research, DiscoveryContext context, Product product) {
    return normalizeSellerOffers(rawOffers, research, context, product, null, Map.of());
  }

  public static SellerSearchResult normalizeSellerOffers(List<Validators.ExtractedOffer> rawOffers,
      MetaClient.Research research, DiscoveryContext context, Product product,
      SourcePlan plan, Map<String, Object> markets) {
    Set<String> knownIds = new HashSet<>();
    Set<String> knownSellers = new HashSet<>();
    for (Offer o : product.offers) { knownIds.add(o.id); knownSellers.add(sellerName(o.seller)); }
    Validators.Extraction extraction = new Validators.Extraction("", List.of(
        new Validators.ExtractedProduct(product.name, "", "", List.of(), null, rawOffers)));
    DiscoveryResult grounded = normalizeExtraction(extraction, research, context, plan, markets);
    List<Offer> offers = new ArrayList<>();
    int known = 0, wrongMarket = 0, duplicate = 0;
    for (Product item : grounded.products) {
      for (Offer offer : item.offers) {
        if (knownIds.contains(offer.id) || knownSellers.contains(sellerName(offer.seller))) { known++; continue; }
        var market = offer.sellerMarket;
        if (context.config.country != null && market != null && !"global".equals(market.countries)
            && !market.serves(context.config.country)) { wrongMarket++; continue; }
        boolean dup = offers.stream().anyMatch(e -> e.id.equals(offer.id)
            || sellerName(e.seller).equals(sellerName(offer.seller)));
        if (dup) { duplicate++; continue; }
        offers.add(offer);
      }
    }
    List<String> skippedParts = new ArrayList<>();
    if (known > 0) skippedParts.add(known + " already-listed seller" + (known == 1 ? "" : "s"));
    if (wrongMarket > 0) skippedParts.add(wrongMarket + " from another market");
    if (duplicate > 0) skippedParts.add(duplicate + " duplicate" + (duplicate == 1 ? "" : "s"));
    String skipped = skippedParts.isEmpty() ? "" : " Skipped " + String.join(", ", skippedParts) + ".";
    SellerSearchResult result = new SellerSearchResult(offers, research.sources(),
        offers.size() + " additional seller" + (offers.size() == 1 ? "" : "s") + " for " + product.name + "." + skipped);
    result.dropped = grounded.dropped;
    return result;
  }

  public static DiscoveryPolicy discoveryPolicy(int pass, long elapsedMs) {
    double minimumSoftMatch = Math.max(0, 0.75 * (1 - Math.max(0, elapsedMs) / 90000.0));
    String strategy = elapsedMs >= 90000 ? "best_available" : elapsedMs >= 45000 ? "broader" : pass == 0 ? "quick_start" : "focused";
    return new DiscoveryPolicy((int) (elapsedMs / 1000), minimumSoftMatch, strategy,
        pass == 0 ? 1 : Shopping.DISCOVERY_MIN_PRODUCTS);
  }

  public static int acceptableProductCount(DiscoveryResult result, DiscoveryContext context, long elapsedMs) {
    double threshold = discoveryPolicy(0, elapsedMs).minimumSoftMatch();
    var ranking = Shopping.rankProducts(result.products, context);
    Set<String> acceptable = new HashSet<>();
    for (var ranked : ranking.ranked) {
      var soft = ranked.constraints.stream()
          .filter(c -> !c.constraint.hard && !c.constraint.attribute.startsWith(Shopping.UNINTERPRETED_PREFIX)).toList();
      boolean ok = soft.isEmpty() || (double) soft.stream().filter(c -> "pass".equals(c.outcome)).count() / soft.size() >= threshold;
      if (ok) acceptable.add(ranked.offerId);
    }
    int count = 0;
    for (Product p : result.products) {
      if (p.offers.stream().anyMatch(o -> acceptable.contains(o.id))) count++;
    }
    return count;
  }

  // ---- discovery ----

  @Override
  public DiscoveryResult discover(DiscoveryContext context, Consumer<DiscoveryResult> onProgress,
                                  Consumer<String> onActivity, Supplier<Boolean> externalCancelled) {
    long started = System.currentTimeMillis();
    long deadline = started + DISCOVERY_TIMEOUT_MS;
    Supplier<Boolean> cancelled = () -> (externalCancelled != null && externalCancelled.get())
        || System.currentTimeMillis() >= deadline;
    AtomicDiscoveryState state = new AtomicDiscoveryState();
    DiagnosticEvent.Scope parentScope = diagnostics != null ? DiagnosticStore.currentScopeSnapshot() : null;
    OfferVerification.Verifier verifier = new OfferVerification.Verifier(pageReader, cancelled);
    Map<String, CompletableFuture<String>> imageFutures = new ConcurrentHashMap<>();
    Map<String, String> resolvedImages = new ConcurrentHashMap<>();
    Object emitLock = new Object();
    Object resultLock = new Object();

    Consumer<String> activity = msg -> { if (onActivity != null) onActivity.accept(msg); };

    java.util.function.Function<DiscoveryResult, Void> emit = ignored -> {
      if (onProgress != null) {
        synchronized (emitLock) {
          DiscoveryResult snapshot;
          synchronized (resultLock) { snapshot = JsonUtils.deepCopy(state.result); }
          onProgress.accept(snapshot);
        }
      }
      return null;
    };

    ShoppingConfig effective = Shopping.effectiveConfig(context);
    SourcePlan plan = Sources.sourcePlan(effective);
    Map<String, Object> markets = Map.of();
    try {
      var catalogEntries = catalog.effective();
      plan = Sources.sourcePlan(effective, catalogEntries);
      markets = Sources.sellerMarkets(catalogEntries);
    } catch (RuntimeException e) {
      Logger.error("discovery.source_catalog.failed", Logger.fields("roundId", context.discoverySessionId));
    }
    Logger.info("discovery.run.started", Logger.fields("roundId", context.discoverySessionId,
        "provider", config.searchProvider(), "previousProducts", context.previousProducts.size(),
        "discardedProducts", context.discardedProducts.size(), "feedback", context.feedback.size(),
        "vertical", plan.vertical(), "plannedSellers", plan.sellers().size(),
        "plannedSpecs", plan.specs().size(), "timeoutMs", DISCOVERY_TIMEOUT_MS));

    boolean timedOut = false;
    int passes = 0;
    Long firstEligibleProductMs = null;
    Map<String, Object> marketsFinal = markets;
    SourcePlan planFinal = plan;

    java.util.function.Consumer<DiscoveryResult> accept = incoming -> {
      List<Product> verifiedProducts = new ArrayList<>();
      for (Product product : incoming.products) {
        Product copy = JsonUtils.deepCopy(product);
        List<Offer> verifiedOffers = new ArrayList<>();
        for (Offer o : copy.offers) verifiedOffers.add(verifier.verify(o));
        copy.offers = verifiedOffers;
        verifiedProducts.add(copy);
      }
      DiscoveryResult verified = new DiscoveryResult(verifiedProducts, incoming.sources, incoming.summary);
      verified.dropped = incoming.dropped;
      for (Product product : verifiedProducts) {
        imageFutures.computeIfAbsent(product.id, pid -> CompletableFuture.supplyAsync(() -> {
          java.util.function.Supplier<String> job = () -> imageFinder.find(product, product.imageUrl, cancelled);
          String image;
          if (diagnostics != null && parentScope != null) {
            image = diagnostics.runWithScope(parentScope,
                () -> DiagnosticStore.traceProductImage(product.id, job, diagnostics), true, diagnostics);
          } else if (diagnostics != null) {
            image = DiagnosticStore.traceProductImage(product.id, job, diagnostics);
          } else {
            image = job.get();
          }
          if (image != null) resolvedImages.put(product.id, image);
          return image;
        }, imageExec));
      }
      synchronized (resultLock) {
        state.result = mergeDiscoveryResults(state.result, verified);
      }
      // Apply any already-resolved images and emit.
      applyResolvedImages(state, resolvedImages);
      emit.apply(null);
    };

    try {
      for (int pass = 0; pass < 3; pass++) {
        long elapsedBefore = System.currentTimeMillis() - started;
        synchronized (resultLock) {
          if (acceptableProductCount(state.result, context, elapsedBefore) >= Shopping.DISCOVERY_MIN_PRODUCTS) break;
        }
        if (cancelled.get()) { timedOut = true; break; }
        long passStarted = System.currentTimeMillis();
        passes++;
        DiscoveryPolicy policy = discoveryPolicy(pass, passStarted - started);
        int acceptableBefore;
        synchronized (resultLock) { acceptableBefore = acceptableProductCount(state.result, context, passStarted - started); }
        ObjectNode input = buildDiscoveryInput(context, effective, planFinal, pass, policy,
            Shopping.DISCOVERY_MIN_PRODUCTS - acceptableBefore, state);
        Logger.info("discovery.pass.started", Logger.fields("roundId", context.discoverySessionId,
            "pass", pass + 1, "needed", Shopping.DISCOVERY_MIN_PRODUCTS - acceptableBefore,
            "vertical", planFinal.vertical(), "plannedSellers", planFinal.sellers().size(),
            "minimumSoftMatch", policy.minimumSoftMatch(), "matchStrategy", policy.matchStrategy(),
            "researchTarget", policy.researchTarget()));
        MetaClient.Research research;
        try {
          activity.accept(pass == 0 ? "Searching the web for products that match your brief."
              : "Searching for more alternatives while keeping your must-haves.");
          if ("brave".equals(config.searchProvider())) {
            DiscoveryResult snap;
            synchronized (resultLock) { snap = state.result; }
            research = braveResearch(context, snap.products, pass, planFinal, cancelled, activity);
          } else {
            research = client.research(config.discoveryModel(), Prompts.DISCOVERY_PROMPT, input, cancelled, null, null);
          }
        } catch (AppError e) {
          if (cancelled.get()) { timedOut = true; break; }
          throw e;
        }
        Logger.info("discovery.research.completed", Logger.fields("roundId", context.discoverySessionId,
            "pass", pass + 1, "durationMs", System.currentTimeMillis() - passStarted,
            "sources", research.sources().size(), "researchChars", research.text().length()));
        if (research.sources().isEmpty()) {
          activity.accept("No sources returned by this search. Trying another search if time allows.");
          Logger.warn("discovery.research.empty", Logger.fields("roundId", context.discoverySessionId, "pass", pass + 1));
          continue;
        }
        List<String> hosts = research.sources().stream().map(s -> Sources.hostOf(s.url))
            .filter(java.util.Objects::nonNull).distinct().toList();
        activity.accept("Comparing search evidence from " + String.join(", ", hosts.subList(0, Math.min(3, hosts.size())))
            + (hosts.size() > 3 ? " and " + (hosts.size() - 3) + " other sites" : "")
            + " with your requirements.");

        Set<String> streamed = ConcurrentHashMap.newKeySet();
        JsonStreamParser parser = new JsonStreamParser("products", node -> {
          Validators.ExtractedProduct parsed = Validators.tryExtractedProduct(node);
          if (parsed == null) return;
          activity.accept("Checking " + parsed.name() + " against your requirements and its source evidence.");
          DiscoveryResult grounded = normalizeExtraction(new Validators.Extraction("", List.of(parsed)),
              research, context, planFinal, marketsFinal);
          if (!grounded.products.isEmpty()) {
            for (Product p : grounded.products) streamed.add(p.id);
            accept.accept(grounded);
          }
        });
        Map<String, Object> extractionInput = new LinkedHashMap<>();
        extractionInput.put("context", input);
        extractionInput.put("research", Map.of("text", research.text(), "sources", research.sources()));
        Validators.Extraction extracted;
        try {
          JsonNode extractedNode = client.structured(config.discoveryModel(), Prompts.EXTRACT_PROMPT, extractionInput,
              Schemas.extraction(),
              Map.of("max_output_tokens", 16000, "reasoning", Map.of("effort", "low")),
              parser::feed, cancelled);
          extracted = Validators.extraction(extractedNode);
        } catch (AppError e) {
          if (cancelled.get()) { timedOut = true; break; }
          throw e;
        }
        DiscoveryResult grounded = normalizeExtraction(extracted, research, context, planFinal, marketsFinal);
        Logger.info("discovery.extraction.completed", Logger.fields("roundId", context.discoverySessionId,
            "pass", pass + 1, "extractedProducts", extracted.products().size(),
            "acceptedProducts", grounded.products.size()));
        for (Product product : grounded.products) {
          if (!streamed.contains(product.id)) {
            activity.accept("Checking " + product.name + " against your requirements and its source evidence.");
            accept.accept(new DiscoveryResult(List.of(product), grounded.sources, ""));
          }
        }
        accept.accept(new DiscoveryResult(List.of(), grounded.sources, grounded.summary));
        if (firstEligibleProductMs == null) {
          synchronized (resultLock) {
            if (eligibleCount(state.result, context) > 0) {
              firstEligibleProductMs = System.currentTimeMillis() - started;
            }
          }
        }
      }
      applyResolvedImages(state, resolvedImages);
      boolean pendingImages = imageFutures.keySet().stream().anyMatch(id -> !resolvedImages.containsKey(id));
      if (pendingImages) activity.accept("Finishing product image checks and preparing your shortlist.");
      for (var future : imageFutures.values()) {
        try { future.join(); } catch (RuntimeException ignored) { }
        if (cancelled.get()) break;
      }
      applyResolvedImages(state, resolvedImages);
      emit.apply(null);
    } finally {
      if (cancelled.get()) timedOut = true;
    }
    DiscoveryResult result;
    synchronized (resultLock) { result = state.result; }
    int count = eligibleCount(result, context);
    if (count < Shopping.DISCOVERY_MIN_PRODUCTS) {
      result.summary = (result.summary == null ? "" : result.summary)
          + ((result.summary == null || result.summary.isEmpty()) ? "" : " ")
          + "Only " + count + " distinct eligible product" + (count == 1 ? "" : "s")
          + " could be grounded after additional searches. We could not reach " + Shopping.DISCOVERY_MIN_PRODUCTS
          + " without breaking your must-haves or inventing offers.";
    }
    if (timedOut) {
      result.summary = (result.summary == null ? "" : result.summary)
          + ((result.summary == null || result.summary.isEmpty()) ? "" : " ")
          + "Search stopped at the 5-minute limit; the products already found are kept.";
    }
    Logger.info("discovery.run.completed", Logger.fields("roundId", context.discoverySessionId,
        "durationMs", System.currentTimeMillis() - started, "products", result.products.size(),
        "eligible", count, "sources", result.sources.size(), "timedOut", timedOut, "passes", passes,
        "firstEligibleProductMs", firstEligibleProductMs));
    return result;
  }

  private static final class AtomicDiscoveryState {
    DiscoveryResult result = new DiscoveryResult(List.of(), List.of(), "");
  }

  private void applyResolvedImages(AtomicDiscoveryState state, Map<String, String> resolvedImages) {
    synchronized (state) {
      for (Product product : state.result.products) {
        String image = resolvedImages.get(product.id);
        if (image != null) product.imageUrl = image;
      }
    }
  }

  private int eligibleCount(DiscoveryResult result, DiscoveryContext context) {
    var ranking = Shopping.rankProducts(result.products, context);
    Set<String> ranked = new HashSet<>();
    for (var r : ranking.ranked) ranked.add(r.offerId);
    int count = 0;
    for (Product p : result.products) {
      if (p.offers.stream().anyMatch(o -> ranked.contains(o.id))) count++;
    }
    return count;
  }

  private ObjectNode buildDiscoveryInput(DiscoveryContext context, ShoppingConfig effective, SourcePlan plan,
                                         int pass, DiscoveryPolicy policy, int productsNeeded, AtomicDiscoveryState state) {
    ObjectNode input = (ObjectNode) JsonUtils.MAPPER.valueToTree(context);
    input.set("effectiveConfig", JsonUtils.MAPPER.valueToTree(effective));
    ObjectNode planNode = JsonUtils.MAPPER.createObjectNode();
    planNode.put("vertical", plan.vertical());
    planNode.set("sellers", hintsNode(plan.sellers()));
    planNode.set("specs", hintsNode(plan.specs()));
    planNode.set("references", hintsNode(plan.references()));
    var nonSellers = JsonUtils.MAPPER.createArrayNode();
    for (String d : plan.nonSellerDomains()) nonSellers.add(d);
    planNode.set("nonSellerDomains", nonSellers);
    input.set("sourcePlan", planNode);
    input.put("searchPass", pass + 1);
    input.put("minimumProducts", Shopping.DISCOVERY_MIN_PRODUCTS);
    input.put("productsNeeded", productsNeeded);
    DiscoveryResult snapshot;
    synchronized (state) { snapshot = state.result; }
    input.set("alreadyFound", JsonUtils.MAPPER.valueToTree(snapshot.products));
    var ranking = Shopping.rankProducts(snapshot.products, context);
    input.set("excludedOffers", JsonUtils.MAPPER.valueToTree(ranking.excluded));
    ObjectNode policyNode = JsonUtils.MAPPER.createObjectNode();
    policyNode.put("elapsedSeconds", policy.elapsedSeconds());
    policyNode.put("minimumSoftMatch", policy.minimumSoftMatch());
    policyNode.put("matchStrategy", policy.matchStrategy());
    policyNode.put("researchTarget", policy.researchTarget());
    input.set("searchPolicy", policyNode);
    return input;
  }

  private tools.jackson.databind.node.ArrayNode hintsNode(List<Sources.SourceHint> hints) {
    var arr = JsonUtils.MAPPER.createArrayNode();
    for (var h : hints) {
      ObjectNode n = JsonUtils.MAPPER.createObjectNode();
      n.put("domain", h.domain());
      n.put("name", h.name());
      n.put("role", h.role());
      if (h.note() != null) n.put("note", h.note());
      arr.add(n);
    }
    return arr;
  }

  // ---- seller search ----

  @Override
  public SellerSearchResult findSellers(DiscoveryContext context, Product product,
                                        Consumer<SellerSearchResult> onProgress,
                                        Consumer<String> onActivity, Supplier<Boolean> externalCancelled) {
    ensureConfigured();
    ShoppingConfig effective = Shopping.effectiveConfig(context);
    SourcePlan plan = Sources.sourcePlan(effective);
    Map<String, Object> markets = Map.of();
    try {
      var catalogEntries = catalog.effective();
      plan = Sources.sourcePlan(effective, catalogEntries);
      markets = Sources.sellerMarkets(catalogEntries);
    } catch (RuntimeException e) {
      Logger.error("seller_search.source_catalog.failed", Logger.fields("sessionId", context.sessionId));
    }
    long started = System.currentTimeMillis();
    Supplier<Boolean> cancelled = () -> (externalCancelled != null && externalCancelled.get())
        || System.currentTimeMillis() - started >= SELLER_SEARCH_TIMEOUT_MS;
    SellerSearchResult[] holder = {new SellerSearchResult(List.of(), List.of(), "")};
    Object lock = new Object();
    SourcePlan planFinal = plan;
    Map<String, Object> marketsFinal = markets;
    List<Map<String, Object>> knownOffers = new ArrayList<>();
    for (Offer o : product.offers) {
      Map<String, Object> ko = new LinkedHashMap<>();
      ko.put("seller", o.seller);
      ko.put("url", o.provenanceUrl);
      ko.put("price", o.price);
      knownOffers.add(ko);
    }
    Map<String, Object> productInput = new LinkedHashMap<>();
    productInput.put("id", product.id);
    productInput.put("name", product.name);
    productInput.put("summary", product.summary);
    productInput.put("knownOffers", knownOffers);
    Map<String, Object> market = new LinkedHashMap<>();
    market.put("country", effective.country);
    market.put("city", effective.city);
    market.put("currency", effective.currency);
    Map<String, Object> input = new LinkedHashMap<>();
    input.put("product", productInput);
    input.put("market", market);
    input.put("sourcePlan", planToMap(planFinal));
    input.put("knownOffers", knownOffers);

    OfferVerification.Verifier verifier = new OfferVerification.Verifier(pageReader, cancelled);
    java.util.function.Consumer<SellerSearchResult> accept = incoming -> {
      SellerSearchResult verified = new SellerSearchResult(new ArrayList<>(), incoming.sources, incoming.summary);
      verified.dropped = incoming.dropped;
      for (Offer o : incoming.offers) verified.offers.add(verifier.verify(o));
      synchronized (lock) {
        holder[0] = mergeSellerSearchResults(holder[0], verified);
      }
      if (onProgress != null) {
        synchronized (lock) { onProgress.accept(JsonUtils.deepCopy(holder[0])); }
      }
    };

    try {
      if (onActivity != null) {
        onActivity.accept("Searching for other " + (effective.country != null ? effective.country : "local")
            + " sellers of " + product.name + ".");
      }
      MetaClient.Research research;
      if ("brave".equals(config.searchProvider())) {
        research = braveSellerResearch(product, effective, planFinal, cancelled, onActivity);
      } else {
        research = client.research(config.sellerSearchModel(), Prompts.SELLER_SEARCH_PROMPT, input, cancelled,
            "high", config.sellerSearchReasoningEffort());
      }
      Logger.info("seller_search.research.completed", Logger.fields("sessionId", context.sessionId,
          "productId", product.id, "durationMs", System.currentTimeMillis() - started,
          "sources", research.sources().size(), "researchChars", research.text().length(),
          "provider", config.searchProvider(), "model", config.sellerSearchModel(),
          "effort", config.sellerSearchReasoningEffort()));
      if (research.sources().isEmpty()) {
        SellerSearchResult empty = new SellerSearchResult(List.of(), List.of(),
            "No additional seller pages were returned for " + product.name + ".");
        if (onProgress != null) onProgress.accept(empty);
        return empty;
      }
      if (onActivity != null) {
        onActivity.accept("Checking " + research.sources().size() + " "
            + (research.sources().size() == 1 ? "page" : "pages") + " for the exact same model.");
      }
      Set<String> streamed = ConcurrentHashMap.newKeySet();
      JsonStreamParser parser = new JsonStreamParser("offers", node -> {
        Validators.ExtractedOffer parsed = Validators.tryExtractedOffer(node);
        if (parsed == null) return;
        SellerSearchResult grounded = normalizeSellerOffers(List.of(parsed), research, context, product, planFinal, marketsFinal);
        if (grounded.offers.isEmpty()) return;
        for (Offer o : grounded.offers) streamed.add(o.id);
        accept.accept(grounded);
      });
      Map<String, Object> extractionInput = new LinkedHashMap<>();
      extractionInput.put("product", productInput);
      extractionInput.put("research", Map.of("text", research.text(), "sources", research.sources()));
      extractionInput.put("knownOffers", knownOffers);
      JsonNode extractedNode = client.structured(config.sellerSearchModel(), Prompts.SELLER_EXTRACT_PROMPT, extractionInput,
          Schemas.sellerExtraction(), Map.of("max_output_tokens", 8000, "reasoning", Map.of("effort", "low")),
          parser::feed, cancelled);
      Validators.SellerExtraction extracted = Validators.sellerExtraction(extractedNode);
      SellerSearchResult grounded = normalizeSellerOffers(extracted.offers(), research, context, product, planFinal, marketsFinal);
      List<Offer> unseen = grounded.offers.stream().filter(o -> !streamed.contains(o.id)).toList();
      SellerSearchResult finalAccept = new SellerSearchResult(unseen, research.sources(),
          (extracted.summary() == null ? "" : extracted.summary())
              + ((extracted.summary() == null || extracted.summary().isEmpty()) ? "" : " ") + grounded.summary);
      finalAccept.dropped = grounded.dropped;
      accept.accept(finalAccept);
      Logger.info("seller_search.completed", Logger.fields("sessionId", context.sessionId, "productId", product.id,
          "durationMs", System.currentTimeMillis() - started, "offers", holder[0].offers.size(),
          "sources", holder[0].sources.size()));
      return holder[0];
    } catch (AppError e) {
      if (cancelled.get()) {
        synchronized (lock) {
          if (!holder[0].offers.isEmpty()) {
            holder[0].summary = (holder[0].summary == null ? "" : holder[0].summary)
                + ((holder[0].summary == null || holder[0].summary.isEmpty()) ? "" : " ")
                + "Seller search stopped at the 2-minute limit; the offers already found are kept.";
            if (onProgress != null) onProgress.accept(JsonUtils.deepCopy(holder[0]));
            return holder[0];
          }
        }
        throw new AppError(504, "Seller search reached its time limit. Please retry.", "SELLER_SEARCH_TIME_LIMIT");
      }
      throw e;
    }
  }

  private Map<String, Object> planToMap(SourcePlan plan) {
    Map<String, Object> p = new LinkedHashMap<>();
    p.put("vertical", plan.vertical());
    p.put("sellers", plan.sellers());
    p.put("specs", plan.specs());
    p.put("references", plan.references());
    p.put("nonSellerDomains", plan.nonSellerDomains());
    return p;
  }

  // ---- Brave ----

  private record BraveItem(String title, String url, String description, List<String> extraSnippets,
                           String thumbOriginal, String thumbSrc, Boolean thumbLogo) {}

  private static final Object BRAVE_LOCK = new Object();
  private static long braveNextRequestAt = 0;

  private void braveThrottle() {
    if (config.braveMinIntervalMs() <= 0) return;
    synchronized (BRAVE_LOCK) {
      long wait = braveNextRequestAt - System.currentTimeMillis();
      if (wait > 0) {
        try { Thread.sleep(wait); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      }
      braveNextRequestAt = System.currentTimeMillis() + config.braveMinIntervalMs();
    }
  }

  private static String searchThumbnail(BraveItem item) {
    if (Boolean.TRUE.equals(item.thumbLogo())) return null;
    if (item.thumbOriginal() != null) {
      String image = Links.safeImageUrl(ProductImages.decodeHtmlEntities(item.thumbOriginal()), List.of(item.url()));
      if (image != null) return ProductImages.isGenericImageUrl(image) ? null : image;
    }
    if (item.thumbSrc() != null) {
      String image = Links.safeImageUrl(ProductImages.decodeHtmlEntities(item.thumbSrc()), List.of(item.url()));
      if (image != null && !ProductImages.isGenericImageUrl(image)) return image;
    }
    return null;
  }

  private static Map<String, String> thumbnailImages(List<BraveItem> items) {
    Map<String, String> images = new HashMap<>();
    for (BraveItem item : items) {
      String image = searchThumbnail(item);
      if (image != null) images.put(item.url(), image);
    }
    return images;
  }

  private List<BraveItem> braveSearchTracked(String query, Supplier<Boolean> cancelled) {
    long started = System.currentTimeMillis();
    String status = "failed";
    try {
      var result = braveSearch(query, 0, cancelled);
      status = "completed";
      return result;
    } finally {
      UsageStore.recordUsage("brave", "web-search", "search", status, System.currentTimeMillis() - started);
    }
  }

  private List<BraveItem> braveSearch(String query, int attempt, Supplier<Boolean> cancelled) {
    if (cancelled != null && cancelled.get()) {
      throw new AppError(504, "The search reached its 5-minute limit.", "SEARCH_TIME_LIMIT");
    }
    braveThrottle();
    if (cancelled != null && cancelled.get()) {
      throw new AppError(504, "The search reached its 5-minute limit.", "SEARCH_TIME_LIMIT");
    }
    String url = braveBaseUrl + "?q=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
        + "&count=15&extra_snippets=true";
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(20))
        .header("X-Subscription-Token", config.braveApiKey())
        .header("Accept", "application/json")
        .GET()
        .build();
    HttpResponse<String> response;
    try {
      response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    } catch (IOException | InterruptedException e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      if (cancelled != null && cancelled.get()) {
        throw new AppError(504, "The search reached its 5-minute limit.", "SEARCH_TIME_LIMIT");
      }
      throw new AppError(502, "Brave search could not be reached. Please retry.", "SEARCH_UNREACHABLE");
    }
    if (response.statusCode() == 429 && attempt == 0) {
      Logger.warn("discovery.brave.rate_limited", Logger.fields("retryInMs",
          Math.max(1100, config.braveMinIntervalMs())));
      try { Thread.sleep(Math.max(1100, config.braveMinIntervalMs())); }
      catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      return braveSearch(query, 1, cancelled);
    }
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      throw new AppError(502, "Brave search rejected the request. Check your search API key, credit and limits.", "SEARCH_PROVIDER_ERROR");
    }
    JsonNode parsed;
    try { parsed = JsonUtils.MAPPER.readTree(response.body()); }
    catch (Exception e) {
      throw new AppError(502, "Brave returned invalid search data.", "SEARCH_INVALID_DATA");
    }
    List<BraveItem> items = new ArrayList<>();
    JsonNode results = parsed.path("web").path("results");
    if (results.isArray()) {
      for (JsonNode r : results) {
        String safe = Links.safeUrl(r.path("url").asString(null));
        if (safe == null) continue;
        List<String> snippets = null;
        if (r.path("extra_snippets").isArray()) {
          snippets = new ArrayList<>();
          for (JsonNode s : r.path("extra_snippets")) snippets.add(s.asString());
        }
        JsonNode thumb = r.path("thumbnail");
        items.add(new BraveItem(
            r.path("title").asString(""), safe, r.path("description").asString(""), snippets,
            thumb.path("original").isTextual() ? thumb.path("original").asString() : null,
            thumb.path("src").isTextual() ? thumb.path("src").asString() : null,
            thumb.path("logo").isBoolean() ? thumb.path("logo").booleanValue() : null));
      }
    }
    return items;
  }

  private List<String> braveQueries(ShoppingConfig config, SourcePlan plan, int pass, List<Product> alreadyFound) {
    List<String> hardLabels = config.requirements.stream().filter(r -> r.hard).map(r -> r.label).toList();
    List<String> broadLabels = config.requirements.stream()
        .filter(r -> r.hard || pass == 0).map(r -> r.label).toList();
    String priceHint = bravePriceHint(config, pass);
    List<String> baseParts = new ArrayList<>();
    for (String v : new String[]{config.category, config.purpose, config.country, config.city, config.currency, priceHint}) {
      if (v != null && !v.isBlank()) baseParts.add(v);
    }
    baseParts.addAll(broadLabels);
    String base = String.join(" ", baseParts);
    String alternatives = "";
    if (pass > 0 && !alreadyFound.isEmpty()) {
      List<String> exclusions = new ArrayList<>();
      for (Product p : alreadyFound.subList(0, Math.min(4, alreadyFound.size()))) exclusions.add("-\"" + p.name + "\"");
      alternatives = "alternative models " + String.join(" ", exclusions);
    }
    String broad = String.join(" ", List.of(base, alternatives, "buy price").stream()
        .filter(s -> s != null && !s.isBlank()).toList());
    if (broad.length() > 300) broad = broad.substring(0, 300);
    List<String> queries = new ArrayList<>();
    queries.add(broad);
    if (!"general".equals(plan.vertical()) && !plan.sellers().isEmpty()) {
      List<Sources.SourceHint> sellers = new ArrayList<>();
      for (int i = 0; i < plan.sellers().size(); i++) {
        if (i % 3 == pass % 3) sellers.add(plan.sellers().get(i));
      }
      for (Sources.SourceHint source : sellers.subList(0, Math.min(3, sellers.size()))) {
        List<String> parts = new ArrayList<>();
        for (String v : new String[]{config.category, config.purpose, config.country, config.city, config.currency,
            "site:" + source.domain()}) {
          if (v != null && !v.isBlank()) parts.add(v);
        }
        parts.addAll(hardLabels);
        parts.add("buy price");
        String q = String.join(" ", parts);
        queries.add(q.length() > 300 ? q.substring(0, 300) : q);
      }
    }
    return queries;
  }

  private String bravePriceHint(ShoppingConfig config, int pass) {
    if (config.budgetHard || pass == 0) {
      if (config.budgetMin != null && config.budgetMax != null) {
        return "between " + trimNum(config.budgetMin) + " and " + trimNum(config.budgetMax) + " " + config.currency;
      }
      if (config.budgetMax != null) return "under " + trimNum(config.budgetMax) + " " + config.currency;
      if (config.budgetMin != null) return "from " + trimNum(config.budgetMin) + " " + config.currency;
    }
    for (Requirement r : config.requirements) {
      if (r.attribute != null && r.attribute.matches("(?i)^(price|total|budget|budgetmax)$")) return r.label;
      if (r.label != null && r.label.matches("(?i).*\\b(price|budget)\\b.*")) return r.label;
    }
    return "";
  }

  private static String trimNum(Double d) {
    if (d == null) return "";
    if (d == Math.rint(d)) return Long.toString(d.longValue());
    return Double.toString(d);
  }

  private MetaClient.Research braveResearch(DiscoveryContext context, List<Product> alreadyFound, int pass,
      SourcePlan plan, Supplier<Boolean> cancelled, Consumer<String> onActivity) {
    long configuredAt = System.currentTimeMillis();
    try { ensureConfigured(); }
    catch (RuntimeException e) {
      UsageStore.recordUsage("brave", "web-search", "search", "failed", System.currentTimeMillis() - configuredAt);
      throw e;
    }
    ShoppingConfig effective = Shopping.effectiveConfig(context);
    List<String> queries = braveQueries(effective, plan, pass, alreadyFound);
    List<Map.Entry<String, List<BraveItem>>> pages = new ArrayList<>();
    List<Exception> failures = new ArrayList<>();
    for (String query : queries) {
      if (cancelled != null && cancelled.get()) break;
      Matcher domain = Pattern.compile("\\bsite:([\\w.-]+)").matcher(query);
      if (onActivity != null) {
        onActivity.accept(domain.find() ? "Looking for product offers on " + domain.group(1) + " via web search."
            : "Searching product offers across the web.");
      }
      try {
        pages.add(Map.entry(query, braveSearchTracked(query, cancelled)));
      } catch (RuntimeException e) {
        failures.add(e);
      }
    }
    Logger.info("discovery.brave.queries", Logger.fields("roundId", context.discoverySessionId,
        "pass", pass + 1, "queries", queries.size(), "completed", pages.size(), "failed", failures.size(),
        "timedOut", cancelled != null && cancelled.get()));
    if (pages.isEmpty()) {
      if (cancelled != null && cancelled.get()) {
        throw new AppError(504, "The search reached its 5-minute limit.", "SEARCH_TIME_LIMIT");
      }
      Exception failure = failures.isEmpty() ? null : failures.get(0);
      if (failure instanceof AppError ae) throw ae;
      throw new AppError(502, "Brave search failed. Please retry.", "SEARCH_PROVIDER_ERROR");
    }
    Map<String, BraveItem> dedup = new LinkedHashMap<>();
    for (var page : pages) for (BraveItem item : page.getValue()) dedup.putIfAbsent(item.url(), item);
    List<BraveItem> items = new ArrayList<>(dedup.values());
    StringBuilder text = new StringBuilder();
    for (var page : pages) {
      if (text.length() > 0) text.append("\n\n");
      text.append("Brave search snippets only; full pages not fetched. Query: ").append(page.getKey()).append("\n");
      List<String> lines = new ArrayList<>();
      for (BraveItem item : page.getValue()) {
        lines.add(item.title() + "\n" + item.url() + "\n" + item.description() + "\n"
            + (item.extraSnippets() != null ? String.join("\n", item.extraSnippets()) : ""));
      }
      text.append(String.join("\n\n", lines));
    }
    String textStr = text.toString();
    if (textStr.length() > 40000) textStr = textStr.substring(0, 40000);
    List<SourceInfo> sources = items.stream().map(i -> new SourceInfo(i.url(), i.title())).toList();
    return new MetaClient.Research(textStr, sources, thumbnailImages(items));
  }

  private MetaClient.Research braveSellerResearch(Product product, ShoppingConfig effective, SourcePlan plan,
      Supplier<Boolean> cancelled, Consumer<String> onActivity) {
    ensureConfigured();
    List<String> known = product.offers.subList(0, Math.min(6, product.offers.size())).stream()
        .map(o -> "-\"" + o.seller + "\"").toList();
    List<String> baseParts = new ArrayList<>();
    for (String v : new String[]{product.name, effective.country, effective.city, effective.currency, "buy price",
        String.join(" ", known)}) {
      if (v != null && !v.isBlank()) baseParts.add(v);
    }
    String base = String.join(" ", baseParts);
    if (base.length() > 300) base = base.substring(0, 300);
    List<String> queries = new ArrayList<>();
    queries.add(base);
    if (!"general".equals(plan.vertical()) && !plan.sellers().isEmpty()) {
      for (Sources.SourceHint source : plan.sellers().subList(0, Math.min(4, plan.sellers().size()))) {
        List<String> parts = new ArrayList<>();
        for (String v : new String[]{product.name, effective.country, "site:" + source.domain(), "buy price"}) {
          if (v != null && !v.isBlank()) parts.add(v);
        }
        String q = String.join(" ", parts);
        queries.add(q.length() > 300 ? q.substring(0, 300) : q);
      }
    }
    List<Map.Entry<String, List<BraveItem>>> pages = new ArrayList<>();
    List<Exception> failures = new ArrayList<>();
    for (String query : queries) {
      if (cancelled != null && cancelled.get()) break;
      Matcher domain = Pattern.compile("\\bsite:([\\w.-]+)").matcher(query);
      if (onActivity != null) {
        onActivity.accept(domain.find() ? "Checking " + domain.group(1) + " for another seller of the same model."
            : "Searching the same market for another seller.");
      }
      try {
        pages.add(Map.entry(query, braveSearchTracked(query, cancelled)));
      } catch (RuntimeException e) {
        failures.add(e);
      }
    }
    if (pages.isEmpty()) {
      if (cancelled != null && cancelled.get()) {
        throw new AppError(504, "The seller search reached its time limit.", "SELLER_SEARCH_TIME_LIMIT");
      }
      Exception failure = failures.isEmpty() ? null : failures.get(0);
      if (failure instanceof AppError ae) throw ae;
      throw new AppError(502, "Seller search failed. Please retry.", "SEARCH_PROVIDER_ERROR");
    }
    Map<String, BraveItem> dedup = new LinkedHashMap<>();
    for (var page : pages) for (BraveItem item : page.getValue()) dedup.putIfAbsent(item.url(), item);
    List<BraveItem> items = new ArrayList<>(dedup.values());
    StringBuilder text = new StringBuilder();
    for (var page : pages) {
      if (text.length() > 0) text.append("\n\n");
      text.append("Brave search snippets only; full pages not fetched. Query: ").append(page.getKey()).append("\n");
      List<String> lines = new ArrayList<>();
      for (BraveItem item : page.getValue()) {
        lines.add(item.title() + "\n" + item.url() + "\n" + item.description() + "\n"
            + (item.extraSnippets() != null ? String.join("\n", item.extraSnippets()) : ""));
      }
      text.append(String.join("\n\n", lines));
    }
    String textStr = text.toString();
    if (textStr.length() > 40000) textStr = textStr.substring(0, 40000);
    List<SourceInfo> sources = items.stream().map(i -> new SourceInfo(i.url(), i.title())).toList();
    return new MetaClient.Research(textStr, sources, null);
  }
}
