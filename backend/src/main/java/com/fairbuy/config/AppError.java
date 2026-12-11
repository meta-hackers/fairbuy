package com.fairbuy.config;

public class AppError extends RuntimeException {
  public final int status;
  public final String code;

  public AppError(int status, String message) { this(status, message, "REQUEST_FAILED"); }

  public AppError(int status, String message, String code) {
    super(message);
    this.status = status;
    this.code = code;
  }

  public static String publicError(Throwable error) {
    return error instanceof AppError ae ? ae.getMessage() : "The request could not be completed. Please try again.";
  }
}
