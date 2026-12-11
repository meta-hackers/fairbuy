package com.fairbuy.store;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import com.fairbuy.config.AppError;
import com.fairbuy.core.JsonUtils;
import com.fairbuy.core.ShoppingSession;
import org.springframework.jdbc.core.JdbcTemplate;

/** Deliberately ephemeral; only local demo and automated tests. Production refuses it. */
public class MemoryStore implements Store {
  private static final class Entry {
    String owner;
    List<SessionRevision> revisions;
    Object startup;
  }

  private static final class MemJob {
    Job job;
    String state; // queued | running | done
    int attempts;
  }

  private final Object lock = new Object();
  private final Map<String, Entry> sessions = new LinkedHashMap<>();
  private final Map<String, MemJob> jobs = new LinkedHashMap<>();
  private PersistedSourceCatalog sourceCatalog;

  @Override
  public ListResult listSessions(String search, String stage, String mode, int page) {
    synchronized (lock) {
      List<SessionSummary> all = new ArrayList<>();
      for (Entry e : sessions.values()) {
        SessionRevision last = e.revisions.get(e.revisions.size() - 1);
        ShoppingSession s = last.session();
        all.add(new SessionSummary(s.id, e.owner, s.stage, s.mode, s.config.category,
            s.createdAt, s.updatedAt, last.archived()));
      }
      String q = search.toLowerCase();
      var filtered = all.stream()
          .filter(s -> (stage == null || stage.isEmpty() || stage.equals(s.stage()))
              && (mode == null || mode.isEmpty() || mode.equals(s.mode()))
              && (s.id().toLowerCase().contains(q) || s.owner().toLowerCase().contains(q)
                  || (s.category() != null && s.category().toLowerCase().contains(q))))
          .sorted(Comparator.comparing(SessionSummary::createdAt).reversed())
          .toList();
      int from = Math.min((page - 1) * 30, filtered.size());
      int to = Math.min(page * 30, filtered.size());
      return new ListResult(filtered.subList(from, to), filtered.size());
    }
  }

  @Override
  public void create(String owner, ShoppingSession session, Object startup) {
    synchronized (lock) {
      long active = sessions.values().stream()
          .filter(e -> e.owner.equals(owner) && !e.revisions.get(e.revisions.size() - 1).archived())
          .count();
      if (active >= 15) throw new AppError(429, "Search limit reached. Close an older search before starting another.");
      if (sessions.containsKey(session.id)) throw Store.conflict();
      Entry e = new Entry();
      e.owner = owner;
      e.revisions = new ArrayList<>(List.of(SessionChanges.revision(null, session, "created")));
      e.startup = JsonUtils.deepCopy(startup);
      sessions.put(session.id, e);
    }
  }

  @Override
  public ShoppingSession latest(String owner) {
    synchronized (lock) {
      Entry found = null;
      for (Entry e : sessions.values()) {
        if (e.owner.equals(owner) && !e.revisions.get(e.revisions.size() - 1).archived()) found = e;
      }
      if (found == null) return null;
      return JsonUtils.deepCopy(found.revisions.get(found.revisions.size() - 1).session());
    }
  }

  @Override
  public ShoppingSession get(String id, String owner) {
    synchronized (lock) {
      Entry e = sessions.get(id);
      if (e == null) throw Store.notFound();
      SessionRevision last = e.revisions.get(e.revisions.size() - 1);
      if (owner != null && (!e.owner.equals(owner) || last.archived())) throw Store.notFound();
      return JsonUtils.deepCopy(last.session());
    }
  }

  @Override
  public List<SessionRevision> history(String id) {
    synchronized (lock) {
      Entry e = sessions.get(id);
      if (e == null) throw Store.notFound();
      return JsonUtils.MAPPER.readValue(JsonUtils.write(e.revisions),
          new tools.jackson.core.type.TypeReference<List<SessionRevision>>() {});
    }
  }

  @Override
  public ShoppingSession append(String id, String owner, Consumer<ShoppingSession> action, Integer expectedVersion) {
    synchronized (lock) {
      Entry e = sessions.get(id);
      if (e == null) throw Store.notFound();
      SessionRevision last = e.revisions.get(e.revisions.size() - 1);
      if (owner != null && !e.owner.equals(owner)) throw Store.notFound();
      if (last.archived()) throw Store.notFound();
      ShoppingSession previous = last.session();
      if (expectedVersion != null && previous.version != expectedVersion) throw Store.conflict();
      ShoppingSession next = SessionChanges.changed(previous, action);
      if (next == null) return JsonUtils.deepCopy(previous);
      e.revisions.add(SessionChanges.revision(previous, next, "changed"));
      for (var round : next.rounds) {
        if ("queued".equals(round.status) && !jobs.containsKey(round.id)) {
          MemJob mj = new MemJob();
          mj.job = new Job(round.id, id, 0, "discovery");
          mj.state = "queued";
          jobs.put(round.id, mj);
        }
      }
      if (next.sellerSearch != null && "queued".equals(next.sellerSearch.status) && !jobs.containsKey(next.sellerSearch.id)) {
        MemJob mj = new MemJob();
        mj.job = new Job(next.sellerSearch.id, id, 0, "seller_search");
        mj.state = "queued";
        jobs.put(next.sellerSearch.id, mj);
      }
      SessionChanges.logQueued(previous, next);
      return JsonUtils.deepCopy(next);
    }
  }

  @Override
  public void archive(String id, String owner) {
    synchronized (lock) {
      Entry e = sessions.get(id);
      if (e == null || !e.owner.equals(owner)) return;
      SessionRevision last = e.revisions.get(e.revisions.size() - 1);
      if (last.archived()) return;
      ShoppingSession next = JsonUtils.deepCopy(last.session());
      next.version++;
      next.updatedAt = Instant.now().toString();
      e.revisions.add(SessionChanges.revision(last.session(), next, "archived"));
    }
  }

  @Override
  public void purge(String id) {
    synchronized (lock) {
      sessions.remove(id);
      jobs.values().removeIf(j -> j.job.sessionId().equals(id));
    }
  }

  @Override
  public Job claim() {
    synchronized (lock) {
      for (MemJob mj : jobs.values()) {
        if (!"queued".equals(mj.state)) continue;
        Entry e = sessions.get(mj.job.sessionId());
        if (e != null && e.revisions.get(e.revisions.size() - 1).archived()) continue;
        mj.state = "running";
        mj.attempts++;
        return new Job(mj.job.id(), mj.job.sessionId(), mj.attempts, mj.job.kind());
      }
      return null;
    }
  }

  @Override
  public void finish(Job job) {
    synchronized (lock) {
      MemJob mj = jobs.get(job.id());
      if (mj != null && mj.attempts == job.attempts()) mj.state = "done";
    }
  }

  @Override
  public PersistedSourceCatalog loadSourceCatalog() {
    synchronized (lock) {
      return sourceCatalog == null ? null : JsonUtils.deepCopy(sourceCatalog);
    }
  }

  @Override
  public void replaceSourceCatalog(PersistedSourceCatalog catalog) {
    synchronized (lock) {
      sourceCatalog = JsonUtils.deepCopy(catalog);
    }
  }

  @Override public void health() {}
  @Override public void close() {}
  @Override public JdbcTemplate jdbcTemplate() { return null; }
}
