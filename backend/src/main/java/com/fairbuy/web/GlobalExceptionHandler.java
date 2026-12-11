package com.fairbuy.web;

import java.util.LinkedHashMap;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import com.fairbuy.config.AppError;
import com.fairbuy.config.Logger;
import com.fairbuy.core.Validators;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class GlobalExceptionHandler {

  private ResponseEntity<Map<String, Object>> respond(HttpStatus status, Map<String, Object> body) {
    return ResponseEntity.status(status).body(body);
  }

  private static Map<String, Object> errorBody(String message, String code, HttpServletRequest req) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("error", message);
    body.put("code", code);
    Object traceId = req == null ? null : req.getAttribute("traceId");
    if (traceId != null) body.put("traceId", traceId);
    return body;
  }

  @ExceptionHandler(RateLimiter.RateLimited.class)
  public ResponseEntity<Map<String, Object>> rateLimited(RateLimiter.RateLimited e) {
    return respond(HttpStatus.valueOf(e.status), new LinkedHashMap<>(e.body));
  }

  @ExceptionHandler(AppError.class)
  public ResponseEntity<Map<String, Object>> appError(AppError e, HttpServletRequest req) {
    return respond(HttpStatus.valueOf(e.status), errorBody(e.getMessage(), e.code, req));
  }

  @ExceptionHandler(Validators.InvalidInput.class)
  public ResponseEntity<Map<String, Object>> invalidInput(Validators.InvalidInput e, HttpServletRequest req) {
    return respond(HttpStatus.BAD_REQUEST, errorBody(e.getMessage(), "INVALID_INPUT", req));
  }

  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<Map<String, Object>> unreadable(HttpMessageNotReadableException e, HttpServletRequest req) {
    return respond(HttpStatus.BAD_REQUEST, errorBody("Invalid JSON or request too large.", "INVALID_BODY", req));
  }

  @ExceptionHandler(NoResourceFoundException.class)
  public ResponseEntity<Map<String, Object>> notFound(NoResourceFoundException e, HttpServletRequest req) {
    String path = req.getRequestURI();
    String message = path.startsWith("/api/admin") ? "Admin endpoint not found."
        : path.startsWith("/api/") ? "API endpoint not found."
        : path.startsWith("/backoffice") ? "Backoffice resource not found." : "Not found.";
    return respond(HttpStatus.NOT_FOUND, errorBody(message, "REQUEST_FAILED", req));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<Map<String, Object>> unexpected(Exception e, HttpServletRequest req) {
    Logger.error("http.request.unexpected", Logger.fields("path", req.getRequestURI(),
        "name", e.getClass().getSimpleName()));
    return respond(HttpStatus.INTERNAL_SERVER_ERROR,
        errorBody("The request could not be completed. Please try again.", "INTERNAL_ERROR", req));
  }
}
