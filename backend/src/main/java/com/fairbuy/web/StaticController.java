package com.fairbuy.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import com.fairbuy.config.AppError;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Serves the built frontend SPA and the static backoffice UI (same layout as the Express host). */
@RestController
public class StaticController {
  private final Path frontendDist;
  private final Path backofficeDir;

  public StaticController(Environment env) {
    this.frontendDist = resolveDir(env, "fairbuy.frontend-dist",
        List.of(Path.of("frontend/dist"), Path.of("../frontend/dist"), Path.of("/app/frontend/dist")));
    this.backofficeDir = resolveDir(env, "fairbuy.backoffice-dir",
        List.of(Path.of("backoffice"), Path.of("../backoffice"), Path.of("/app/backoffice")));
  }

  private static Path resolveDir(Environment env, String property, List<Path> candidates) {
    String configured = env.getProperty(property);
    if (configured != null && !configured.isBlank()) {
      Path p = Path.of(configured);
      return Files.isDirectory(p) ? p : null;
    }
    for (Path candidate : candidates) {
      if (Files.isDirectory(candidate)) return candidate.toAbsolutePath().normalize();
    }
    return null;
  }

  private static final Map<String, String> TYPES = Map.ofEntries(
      Map.entry("html", "text/html; charset=utf-8"),
      Map.entry("js", "text/javascript; charset=utf-8"),
      Map.entry("css", "text/css; charset=utf-8"),
      Map.entry("json", "application/json"),
      Map.entry("svg", "image/svg+xml"),
      Map.entry("png", "image/png"),
      Map.entry("jpg", "image/jpeg"),
      Map.entry("jpeg", "image/jpeg"),
      Map.entry("webp", "image/webp"),
      Map.entry("ico", "image/x-icon"),
      Map.entry("txt", "text/plain; charset=utf-8"),
      Map.entry("woff2", "font/woff2"));

  private ResponseEntity<byte[]> serveFile(Path file, String cacheControl) throws IOException {
    String name = file.getFileName().toString();
    String ext = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT) : "";
    byte[] bytes = Files.readAllBytes(file);
    return ResponseEntity.ok()
        .contentType(MediaType.parseMediaType(TYPES.getOrDefault(ext, "application/octet-stream")))
        .header(HttpHeaders.CACHE_CONTROL, cacheControl)
        .header(HttpHeaders.CONTENT_LENGTH, String.valueOf(bytes.length))
        .body(bytes);
  }

  private static Path resolveUnder(Path root, String relative) {
    if (root == null || relative == null) return null;
    Path normalizedRoot = root.toAbsolutePath().normalize();
    Path resolved = normalizedRoot.resolve(relative).normalize();
    if (!resolved.startsWith(normalizedRoot)) return null;
    // dotfiles denied (express.static dotfiles:'deny')
    for (Path segment : resolved) {
      if (segment.toString().startsWith(".") && segment.toString().length() > 1) return null;
    }
    return resolved;
  }

  @GetMapping("/backoffice")
  public ResponseEntity<Void> backofficeRedirect() {
    return ResponseEntity.status(302).header(HttpHeaders.LOCATION, "/backoffice/").build();
  }

  @GetMapping("/**")
  public ResponseEntity<byte[]> handle(HttpServletRequest req) throws IOException {
    String path = req.getRequestURI();
    if (path.startsWith("/api/") || path.equals("/api")) {
      throw new AppError(404, "API endpoint not found.");
    }
    if (path.equals("/backoffice")) {
      return ResponseEntity.status(302).header(HttpHeaders.LOCATION, "/backoffice/").build();
    }
    if (path.startsWith("/backoffice/")) {
      String relative = path.substring("/backoffice/".length());
      if (relative.isEmpty()) relative = "index.html";
      Path file = resolveUnder(backofficeDir, relative);
      if (file == null || !Files.isRegularFile(file)) {
        throw new AppError(404, "Backoffice resource not found.");
      }
      return serveFile(file, "no-store");
    }
    if (frontendDist != null) {
      String relative = path.startsWith("/") ? path.substring(1) : path;
      if (!relative.isEmpty()) {
        Path file = resolveUnder(frontendDist, relative);
        if (file != null && Files.isRegularFile(file) && !file.getFileName().toString().equals("index.html")) {
          return serveFile(file, "public, max-age=3600");
        }
      }
      Path index = frontendDist.resolve("index.html");
      if (Files.isRegularFile(index)) {
        return serveFile(index, "no-cache");
      }
    }
    throw new AppError(404, "Not found.");
  }
}
