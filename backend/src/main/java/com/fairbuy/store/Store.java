package com.fairbuy.store;

import java.util.List;
import java.util.function.Consumer;
import com.fairbuy.config.AppError;
import com.fairbuy.core.ShoppingSession;
import com.fairbuy.core.SourceEntry;
import org.springframework.jdbc.core.JdbcTemplate;

public interface Store extends SourceCatalogRepository {

  record Job(String id, String sessionId, int attempts, String kind) {}

  record SessionRevision(int version, Integer parentVersion, String kind, boolean archived,
                         List<String> revokedFeedbackIds, String createdAt, ShoppingSession session) {}

  record SessionSummary(String id, String owner, String stage, String mode, String category,
                        String createdAt, String updatedAt, boolean archived) {}

  record ListResult(List<SessionSummary> sessions, long total) {}

  record PersistedSourceCatalog(List<SourceEntry> entries, String url, String fetchedAt, String version) {}

  ListResult listSessions(String search, String stage, String mode, int page);

  void create(String owner, ShoppingSession session, Object startup);

  ShoppingSession latest(String owner);

  /** owner null => any owner (admin/worker reads also see archived state). */
  ShoppingSession get(String id, String owner);

  /** Only synchronous, side-effect-free changes may be retried by the store. */
  ShoppingSession append(String id, String owner, Consumer<ShoppingSession> action, Integer expectedVersion);

  List<SessionRevision> history(String id);

  void archive(String id, String owner);

  void purge(String id);

  Store.Job claim();

  void finish(Store.Job job);

  void health();

  void close();

  /** null when running on the memory store. */
  JdbcTemplate jdbcTemplate();

  static AppError notFound() {
    return new AppError(404, "This search was not found or has been closed.", "NOT_FOUND");
  }

  static AppError conflict() {
    return new AppError(409, "This search changed while the operation was running. Review the latest state and retry.", "SESSION_CONFLICT");
  }
}
