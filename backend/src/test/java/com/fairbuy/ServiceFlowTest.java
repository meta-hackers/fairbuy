package com.fairbuy;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import com.fairbuy.ai.DemoAIProvider;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Settings;
import com.fairbuy.core.ShoppingConfig;
import com.fairbuy.core.ShoppingLocation;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.Validators;
import com.fairbuy.diagnostics.DiagnosticStore;
import com.fairbuy.diagnostics.UsageStore;
import com.fairbuy.service.ShoppingService;
import com.fairbuy.store.MemoryStore;
import com.fairbuy.store.Store;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ServiceFlowTest {
  private MemoryStore store;
  private ShoppingService service;
  private static final String OWNER = "owner-hash-1";

  @BeforeEach
  void setup() {
    store = new MemoryStore();
    var config = TestSettings.fromMap(Map.of("FAIRBUY_MODE", "demo", "NODE_ENV", "test"));
    service = new ShoppingService(store, new DemoAIProvider(), "demo", new UsageStore(null), config,
        new DiagnosticStore(null), new com.fairbuy.ai.IllustrationClassifier(config));
  }

  private ShoppingSession readySession() {
    var session = service.create(OWNER, null);
    service.message(session.id, OWNER, "ask", "A laptop for coding in Italy, budget \u20ac700");
    return store.get(session.id, OWNER);
  }

  private ShoppingSession discovered(ShoppingSession session) {
    service.discover(session.id, OWNER);
    Store.Job job = store.claim();
    assertNotNull(job);
    service.runJob(job);
    return store.get(session.id, OWNER);
  }

  @Test
  void createAskDiscoverySelectFlow() {
    var session = readySession();
    assertTrue(session.ready);
    assertEquals("IT", session.config.country);
    assertEquals(700.0, session.config.budgetMax);

    var done = discovered(session);
    var round = done.rounds.get(done.rounds.size() - 1);
    assertEquals("complete", round.status);
    assertEquals(6, round.products.size());
    assertNotNull(round.ranking);
    assertFalse(round.ranking.ranked.isEmpty());
    assertNotNull(round.durationMs);

    String productId = round.products.get(0).id;
    var selected = service.select(session.id, OWNER, productId);
    assertEquals("buy", selected.stage);
    assertEquals(productId, selected.selectedProductId);

    var sellers = service.findSellers(session.id, OWNER, productId);
    assertEquals("queued", sellers.sellerSearch.status);
    Store.Job job = store.claim();
    assertNotNull(job);
    assertEquals("seller_search", job.kind());
    service.runJob(job);
    var after = store.get(session.id, OWNER);
    assertEquals("complete", after.sellerSearch.status);
    assertEquals(productId, after.selectedProductId);
  }

  @Test
  void learnDiscardsProductAndUndoRestores() {
    var session = discovered(readySession());
    var round = session.rounds.get(session.rounds.size() - 1);
    String firstProduct = round.products.get(0).id;
    var learned = service.learn(session.id, OWNER,
        new Validators.LearnInput(firstProduct, "Too heavy"));
    assertEquals(1, learned.feedback.size());
    var retainedRound = learned.rounds.get(learned.rounds.size() - 1);
    assertTrue(retainedRound.products.stream().noneMatch(p -> p.id.equals(firstProduct)));
    assertEquals(round.products.size() - 1, retainedRound.products.size());

    // The learn round must finish before undo (mutations are blocked while searching).
    Store.Job learnJob = store.claim();
    assertNotNull(learnJob);
    service.runJob(learnJob);
    learned = store.get(session.id, OWNER);

    String feedbackId = learned.feedback.get(0).id;
    var undone = service.undo(session.id, OWNER, feedbackId);
    assertTrue(undone.feedback.isEmpty());
    // The fresh round's discovery (context no longer discards it) brings the product back.
    Store.Job undoJob = store.claim();
    assertNotNull(undoJob);
    service.runJob(undoJob);
    var restored = store.get(session.id, OWNER);
    var restoredRound = restored.rounds.get(restored.rounds.size() - 1);
    assertTrue(restoredRound.products.stream().anyMatch(p -> p.id.equals(firstProduct)));
  }

  @Test
  void ownershipIsEnforced() {
    var session = service.create("owner-a", null);
    var error = assertThrows(AppError.class, () -> store.get(session.id, "owner-b"));
    assertEquals(404, error.status);
    assertThrows(AppError.class, () -> service.message(session.id, "owner-b", "ask", "hi"));
  }

  @Test
  void archiveHidesSessionFromOwnerButKeepsHistory() {
    var session = readySession();
    store.archive(session.id, OWNER);
    assertThrows(AppError.class, () -> store.get(session.id, OWNER));
    var history = store.history(session.id);
    assertTrue(history.size() >= 2);
    assertTrue(history.get(history.size() - 1).archived());
    // Admin read (no owner) still sees it.
    assertNotNull(store.get(session.id, null));
  }

  @Test
  void staleVersionAppendConflicts() {
    var session = readySession();
    int version = session.version;
    service.locate(session.id, OWNER, new ShoppingLocation("CH", "Zurich", "CHF"), false);
    var error = assertThrows(AppError.class, () ->
        store.append(session.id, OWNER, s -> { s.config.city = "Later"; }, version));
    assertEquals(409, error.status);
    assertEquals("SESSION_CONFLICT", error.code);
  }

  @Test
  void locationOnlyIfMissingPreservesCountry() {
    var session = readySession();
    var located = service.locate(session.id, OWNER, new ShoppingLocation("CH", "Zurich", "CHF"), true);
    assertEquals("IT", located.config.country);
    var manual = service.locate(session.id, OWNER, new ShoppingLocation("CH", "Zurich", "CHF"), false);
    assertEquals("CH", manual.config.country);
    assertEquals("CHF", manual.config.currency);
  }

  @Test
  void missingQuestionIsStoredOnRound() {
    var session = discovered(readySession());
    var explained = service.explainMissing(session.id, OWNER, "Aster 14");
    var round = explained.rounds.get(explained.rounds.size() - 1);
    assertNotNull(round.missingQuestions);
    assertEquals(1, round.missingQuestions.size());
    assertEquals("shown", round.missingQuestions.get(0).cause);
  }

  @Test
  void configureRequiresReadyAsk() {
    var session = service.create(OWNER, null);
    ShoppingConfig config = ShoppingConfig.empty();
    config.category = "laptop";
    var error = assertThrows(AppError.class, () -> service.configure(session.id, OWNER, config));
    assertEquals(409, error.status);
  }

  @Test
  void searchLimitPerOwner() {
    for (int i = 0; i < 15; i++) service.create(OWNER, null);
    var error = assertThrows(AppError.class, () -> service.create(OWNER, null));
    assertEquals(429, error.status);
  }
}
