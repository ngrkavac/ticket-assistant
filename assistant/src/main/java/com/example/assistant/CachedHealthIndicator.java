package com.example.assistant;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

/**
 * Runs a probe of a dependency with a timeout and remembers the result for a while, so frequent
 * probe requests (Kubernetes readiness every few seconds, Prometheus, several replicas of a
 * monitor) cause at most one call to the dependency per {@code ttl}, and a hanging dependency
 * delays a health request by at most {@code timeout}. Failures are cached too, otherwise a down
 * dependency would be hit by every request.
 *
 * <p>Only the exception class is reported, never its message (it may contain URLs).
 */
final class CachedHealthIndicator implements HealthIndicator {

  private final Supplier<Health> probe;

  private final Duration timeout;

  private final long ttlNanos;

  private final LongSupplier nanoClock;

  private Health cached;

  private long cachedAt;

  CachedHealthIndicator(
      Supplier<Health> probe, Duration timeout, Duration ttl, LongSupplier nanoClock) {
    this.probe = probe;
    this.timeout = timeout;
    this.ttlNanos = ttl.toNanos();
    this.nanoClock = nanoClock;
  }

  @Override
  public synchronized Health health() {
    long now = nanoClock.getAsLong();
    if (cached == null || now - cachedAt >= ttlNanos) {
      cached = run();
      cachedAt = now;
    }
    return cached;
  }

  private Health run() {
    CompletableFuture<Health> future =
        CompletableFuture.supplyAsync(probe, task -> Thread.ofVirtual().start(task));
    try {
      return future.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException e) {
      future.cancel(true);
      return down("no answer within " + timeout.toMillis() + " ms");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return down("interrupted");
    } catch (ExecutionException e) {
      return down(e.getCause().getClass().getSimpleName());
    }
  }

  private static Health down(String error) {
    return Health.down().withDetail("error", error).build();
  }
}
