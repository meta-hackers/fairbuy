package com.fairbuy.web;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import com.fairbuy.config.Scrypt;
import org.springframework.jdbc.core.JdbcTemplate;

/** Admin login sessions: PostgreSQL when available, memory otherwise (port of admin.ts session handling). */
public class AdminSessionStore {
  public record Session(String username, String credentialHash, Instant expiresAt) {}

  private final JdbcTemplate jdbc; // nullable
  private final Map<String, Session> memory = new ConcurrentHashMap<>();

  public AdminSessionStore(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public boolean persistent() { return jdbc != null; }

  public void create(String tokenHash, String oldTokenHash, Session session) {
    long now = System.currentTimeMillis();
    if (jdbc != null) {
      jdbc.update("DELETE FROM admin_sessions WHERE expires_at <= now() OR token_hash = ?", oldTokenHash);
      jdbc.update("INSERT INTO admin_sessions (token_hash, username, credential_hash, expires_at) VALUES (?, ?, ?, ?)",
          tokenHash, session.username(), session.credentialHash(),
          java.sql.Timestamp.from(session.expiresAt()));
    } else {
      memory.entrySet().removeIf(e -> e.getValue().expiresAt().toEpochMilli() <= now || e.getKey().equals(oldTokenHash));
      memory.put(tokenHash, session);
    }
  }

  public Session find(String tokenHash) {
    if (jdbc != null) {
      var rows = jdbc.query("SELECT username, credential_hash, expires_at FROM admin_sessions WHERE token_hash = ? AND expires_at > now()",
          (rs, n) -> new Session(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()), tokenHash);
      return rows.isEmpty() ? null : rows.get(0);
    }
    Session s = memory.get(tokenHash);
    if (s == null || s.expiresAt().toEpochMilli() <= System.currentTimeMillis()) return null;
    return s;
  }

  public void delete(String tokenHash) {
    if (jdbc != null) jdbc.update("DELETE FROM admin_sessions WHERE token_hash = ?", tokenHash);
    else memory.remove(tokenHash);
  }

  public static String tokenHashOf(String token) {
    return Scrypt.sha256Hex(token == null ? "" : token);
  }
}
