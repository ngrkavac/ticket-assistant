package com.example.assistant;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;

class CachedHealthIndicatorTests {

  private final AtomicLong nanos = new AtomicLong();

  private final AtomicInteger probes = new AtomicInteger();

  private CachedHealthIndicator indicator(Supplier<Health> probe) {
    return new CachedHealthIndicator(
        probe, Duration.ofMillis(200), Duration.ofSeconds(10), nanos::get);
  }

  @Test
  void theResultIsCachedForTenSeconds() {
    CachedHealthIndicator indicator =
        indicator(
            () -> {
              probes.incrementAndGet();
              return Health.up().build();
            });
    assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    nanos.set(Duration.ofSeconds(9).toNanos());
    indicator.health();
    assertThat(probes).hasValue(1);
    nanos.set(Duration.ofSeconds(10).toNanos());
    indicator.health();
    assertThat(probes).hasValue(2);
  }

  @Test
  void aFailureIsReportedByClassOnlyAndCachedToo() {
    CachedHealthIndicator indicator =
        indicator(
            () -> {
              probes.incrementAndGet();
              throw new IllegalStateException("http://secret-host/failed");
            });
    Health health = indicator.health();
    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails()).containsEntry("error", "IllegalStateException");
    indicator.health();
    assertThat(probes).hasValue(1);
  }

  @Test
  void aHangingProbeIsDownAfterTheTimeout() {
    CachedHealthIndicator indicator =
        indicator(
            () -> {
              try {
                Thread.sleep(5_000);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return Health.up().build();
            });
    long start = System.nanoTime();
    Health health = indicator.health();
    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails().get("error").toString()).contains("200 ms");
  }
}
