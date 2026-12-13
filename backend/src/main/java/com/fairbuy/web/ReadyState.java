package com.fairbuy.web;

import java.util.concurrent.atomic.AtomicBoolean;

/** Readiness gate: /healthz always ok; /health only after migrations + catalog load. */
public class ReadyState {
  private final AtomicBoolean ready = new AtomicBoolean(false);
  public boolean isReady() { return ready.get(); }
  public void setReady() { ready.set(true); }
}
