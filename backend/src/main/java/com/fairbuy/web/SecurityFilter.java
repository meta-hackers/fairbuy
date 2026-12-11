package com.fairbuy.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.config.Scrypt;
import com.fairbuy.config.Settings;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * Owner cookies, app-access gate, CSRF/Origin checks, security headers,
 * body limit and the global API rate limit — port of the middleware in app.ts.
 */
@Component
public class SecurityFilter extends OncePerRequestFilter {
  private static final Set<String> GATE_EXEMPT = Set.of("/api/bootstrap", "/api/access", "/api/location/reverse");
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final long BODY_LIMIT = 32 * 1024;

  private final Settings config;
  private final RateLimiter limiter;
  private final ObjectMapper mapper;

  public SecurityFilter(Settings config, RateLimiter limiter, ObjectMapper mapper) {
    this.config = config;
    this.limiter = limiter;
    this.mapper = mapper;
  }

  public static String clientIp(HttpServletRequest req, Settings config) {
    if (config.isProduction()) {
      String forwarded = req.getHeader("X-Forwarded-For");
      if (forwarded != null && !forwarded.isBlank()) return forwarded.split(",")[0].trim();
    }
    return req.getRemoteAddr();
  }

  static String sha256(String value) { return Scrypt.sha256Hex(value); }

  static boolean constantTimeEquals(String a, String b) {
    byte[] ha = sha256(a).getBytes(StandardCharsets.UTF_8);
    byte[] hb = sha256(b).getBytes(StandardCharsets.UTF_8);
    return MessageDigest.isEqual(ha, hb);
  }

  static Map<String, String> parseCookies(HttpServletRequest req) {
    Map<String, String> out = new LinkedHashMap<>();
    String header = req.getHeader("Cookie");
    if (header == null) return out;
    for (String part : header.split(";")) {
      String trimmed = part.trim();
      int eq = trimmed.indexOf('=');
      if (eq > 0) out.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
    }
    return out;
  }

  static String cookieHeader(String name, String value, long maxAgeSeconds, String path, String sameSite, boolean secure) {
    StringBuilder sb = new StringBuilder();
    sb.append(name).append("=").append(value)
        .append("; Path=").append(path)
        .append("; Max-Age=").append(maxAgeSeconds)
        .append("; HttpOnly")
        .append("; SameSite=").append(sameSite);
    if (secure) sb.append("; Secure");
    return sb.toString();
  }

  public static String ownerCookieHeader(String token, boolean secure) {
    return cookieHeader("fairbuy_owner", token, 7 * 86400, "/", "Lax", secure);
  }

  private void securityHeaders(HttpServletResponse res) {
    boolean prod = config.isProduction();
    String csp = "default-src 'self'; img-src 'self' data:; connect-src 'self'; script-src 'self'; "
        + "style-src 'self' 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'; "
        + "base-uri 'self'; object-src 'none'" + (prod ? "; upgrade-insecure-requests" : "");
    res.setHeader("Content-Security-Policy", csp);
    if (prod) res.setHeader("Strict-Transport-Security", "max-age=31536000; includeSubDomains");
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("Referrer-Policy", "no-referrer");
    res.setHeader("X-Frame-Options", "SAMEORIGIN");
    res.setHeader("X-DNS-Prefetch-Control", "off");
    res.setHeader("X-Download-Options", "noopen");
    res.setHeader("Cross-Origin-Opener-Policy", "same-origin");
    res.setHeader("Origin-Agent-Cluster", "?1");
    res.setHeader("X-Permitted-Cross-Domain-Policies", "none");
  }

  private void writeError(HttpServletResponse res, AppError e) throws IOException {
    if (e instanceof RateLimiter.RateLimited rl) {
      res.setStatus(429);
      res.setContentType("application/json");
      res.getWriter().write(mapper.writeValueAsString(rl.body));
      return;
    }
    res.setStatus(e.status);
    res.setContentType("application/json");
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("error", e.getMessage());
    body.put("code", e.code);
    res.getWriter().write(mapper.writeValueAsString(body));
  }

  private String expectedOrigin(HttpServletRequest req) {
    if (config.APP_ORIGIN != null && !config.APP_ORIGIN.isBlank()) return config.APP_ORIGIN;
    if (config.RENDER_EXTERNAL_URL != null && !config.RENDER_EXTERNAL_URL.isBlank()) return config.RENDER_EXTERNAL_URL;
    String proto;
    if (config.isProduction() && req.getHeader("X-Forwarded-Proto") != null) {
      proto = req.getHeader("X-Forwarded-Proto").split(",")[0].trim();
    } else {
      proto = req.isSecure() ? "https" : "http";
    }
    String host = req.getHeader("Host");
    if (host == null || host.isBlank()) host = req.getServerName() + ":" + req.getServerPort();
    return proto + "://" + host;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws ServletException, IOException {
    securityHeaders(res);
    String path = req.getRequestURI();
    String method = req.getMethod();
    boolean isApi = path.equals("/api") || path.startsWith("/api/");
    long started = System.currentTimeMillis();
    try {
      if (isApi) {
        res.setHeader("Cache-Control", "no-store");
        limiter.check("api:" + clientIp(req, config), 1800, 15 * 60_000L, "Too many requests. Please try again later.");
        if (req.getContentLengthLong() > BODY_LIMIT) {
          throw new AppError(400, "Invalid JSON or request too large.", "INVALID_BODY");
        }
        boolean write = !Set.of("GET", "HEAD", "OPTIONS").contains(method.toUpperCase());
        if (write) {
          if (!"1".equals(req.getHeader("X-Fairbuy-Request"))) {
            throw new AppError(403, "Missing request verification header.");
          }
          String origin = req.getHeader("Origin");
          String expected = expectedOrigin(req);
          boolean devOrigin = origin != null && !config.isProduction()
              && Set.of("http://localhost:5173", "http://127.0.0.1:5173").contains(origin);
          if (origin != null && !origin.equals(expected) && !devOrigin) {
            throw new AppError(403, "Cross-origin requests are not allowed.");
          }
        }
        Map<String, String> cookies = parseCookies(req);
        String ownerToken = cookies.get("fairbuy_owner");
        if (ownerToken == null || !ownerToken.matches("^[a-f0-9]{64}$")) {
          byte[] bytes = new byte[32];
          RANDOM.nextBytes(bytes);
          ownerToken = HexFormat.of().formatHex(bytes);
          res.addHeader("Set-Cookie", ownerCookieHeader(ownerToken, config.isProduction()));
        }
        String ownerHash = sha256(ownerToken);
        boolean access = config.APP_ACCESS_TOKEN == null || config.APP_ACCESS_TOKEN.isEmpty()
            || constantTimeEquals(cookies.getOrDefault("fairbuy_access", ""), sha256(config.APP_ACCESS_TOKEN + ":" + ownerToken));
        req.setAttribute("ownerHash", ownerHash);
        req.setAttribute("ownerToken", ownerToken);
        req.setAttribute("access", access);
        boolean adminPath = path.equals("/api/admin") || path.startsWith("/api/admin/");
        if (!adminPath && !GATE_EXEMPT.contains(path) && !access) {
          throw new AppError(401, "Enter the app password to continue.", "ACCESS_REQUIRED");
        }
      }
      chain.doFilter(req, res);
    } catch (RateLimiter.RateLimited e) {
      writeError(res, e);
    } catch (AppError e) {
      writeError(res, e);
    } catch (RuntimeException e) {
      Logger.error("http.request.unexpected", Logger.fields("path", path, "name", e.getClass().getSimpleName()));
      if (!res.isCommitted()) {
        writeError(res, new AppError(500, "The request could not be completed. Please try again.", "INTERNAL_ERROR"));
      }
    } finally {
      if (isApi && !Set.of("GET", "HEAD", "OPTIONS").contains(method.toUpperCase())) {
        Logger.info("http.write", Logger.fields("method", method, "path", path,
            "status", res.getStatus(), "durationMs", System.currentTimeMillis() - started));
      }
    }
  }
}
