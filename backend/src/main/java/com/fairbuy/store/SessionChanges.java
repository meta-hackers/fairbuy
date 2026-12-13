package com.fairbuy.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import com.fairbuy.config.Logger;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.ShoppingSession;

/** Shared append semantics (port of `changed`/`revision` in store.ts). */
public final class SessionChanges {
  private SessionChanges() {}

  public static Store.SessionRevision revision(ShoppingSession previous, ShoppingSession session, String kind) {
    List<String> revoked = new ArrayList<>();
    if (previous != null) {
      for (var f : previous.feedback) {
        if (session.feedback.stream().noneMatch(cur -> cur.id.equals(f.id))) revoked.add(f.id);
      }
    }
    return new Store.SessionRevision(session.version, previous == null ? null : previous.version,
        kind, "archived".equals(kind), revoked, session.updatedAt, JsonUtils.deepCopy(session));
  }

  /** Returns null for a no-op change. */
  public static ShoppingSession changed(ShoppingSession previous, Consumer<ShoppingSession> action) {
    ShoppingSession next = JsonUtils.deepCopy(previous);
    action.accept(next);
    checkImmutable(previous, next, "id", previous.id, next.id);
    checkImmutable(previous, next, "version", previous.version, next.version);
    checkImmutable(previous, next, "createdAt", previous.createdAt, next.createdAt);
    checkImmutable(previous, next, "mode", previous.mode, next.mode);
    checkImmutable(previous, next, "askSessionId", previous.askSessionId, next.askSessionId);
    checkImmutable(previous, next, "configureSessionId", previous.configureSessionId, next.configureSessionId);
    if (JsonUtils.write(next).equals(JsonUtils.write(previous))) return null;
    next.version++;
    next.updatedAt = Instant.now().toString();
    return next;
  }

  private static void checkImmutable(ShoppingSession previous, ShoppingSession next, String field, Object before, Object after) {
    boolean same = (before == null && after == null) || (before != null && before.equals(after));
    if (!same) throw new IllegalStateException("Session identity field " + field + " is immutable.");
  }

  public static void logQueued(ShoppingSession previous, ShoppingSession next) {
    for (var round : next.rounds) {
      if (previous.rounds.stream().noneMatch(prior -> prior.id.equals(round.id))) {
        Logger.info("discovery.round.queued", Logger.fields(
            "sessionId", next.id, "version", next.version, "roundId", round.id, "round", round.number,
            "trigger", round.trigger,
            "previousProducts", round.context.previousProducts.size(),
            "feedback", round.context.feedback.size()));
      }
    }
  }
}
