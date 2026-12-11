package com.fairbuy.service;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import com.fairbuy.config.Logger;
import com.fairbuy.store.Store;

/** Leased discovery queue pump — port of backend/src/worker.ts (max 4 concurrent jobs). */
public class DiscoveryWorker {
  private static final int MAX_CONCURRENT_JOBS = 4;

  private final ShoppingService service;
  private final BooleanSupplier ready;
  private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
    Thread t = new Thread(r, "fairbuy-worker-pump");
    t.setDaemon(true);
    return t;
  });
  private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
    Thread t = new Thread(r, "fairbuy-worker-job");
    t.setDaemon(true);
    return t;
  });
  private final AtomicBoolean stopped = new AtomicBoolean(false);
  private final AtomicBoolean pumping = new AtomicBoolean(false);
  private final AtomicInteger active = new AtomicInteger(0);
  private final Set<Future<?>> tasks = ConcurrentHashMap.newKeySet();

  public DiscoveryWorker(ShoppingService service, BooleanSupplier ready) {
    this.service = service;
    this.ready = ready;
  }

  public void start() {
    scheduler.scheduleAtFixedRate(this::pump, 0, 1, TimeUnit.SECONDS);
  }

  private void pump() {
    if (stopped.get() || pumping.get() || active.get() >= MAX_CONCURRENT_JOBS || !ready.getAsBoolean()) return;
    if (!pumping.compareAndSet(false, true)) return;
    try {
      while (!stopped.get() && active.get() < MAX_CONCURRENT_JOBS) {
        Store.Job job;
        try {
          job = service.store.claim();
        } catch (RuntimeException e) {
          Logger.error("discovery.queue.unavailable");
          break;
        }
        if (job == null) break;
        active.incrementAndGet();
        Logger.info("discovery.job.claimed", Logger.fields("sessionId", job.sessionId(), "roundId", job.id(),
            "attempt", job.attempts(), "active", active.get()));
        CompletableFuture<Void> task = CompletableFuture.runAsync(() -> {
          try {
            service.runJob(job);
          } catch (RuntimeException e) {
            Logger.error("discovery.job.persistence_failed", Logger.fields("sessionId", job.sessionId(), "roundId", job.id()));
          } finally {
            active.decrementAndGet();
          }
        }, executor);
        tasks.add(task);
        task.whenComplete((v, e) -> tasks.remove(task));
      }
    } finally {
      pumping.set(false);
    }
  }

  public void stop() {
    stopped.set(true);
    scheduler.shutdownNow();
    for (Future<?> task : tasks) {
      try { task.get(8, TimeUnit.SECONDS); }
      catch (Exception ignored) { }
    }
    executor.shutdownNow();
  }
}
