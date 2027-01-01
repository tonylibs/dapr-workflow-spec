package io.dws.controller.k8s;

import java.time.Duration;
import java.time.Instant;

/** Virtual time: {@code sleep} advances it and runs a hook that plays the part of Knative. */
class FakeDeployClock extends DeployClock {

  private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

  private Instant now = START;
  private Runnable onSleep = () -> {};

  void onSleep(Runnable hook) {
    this.onSleep = hook;
  }

  /** Time passing without a sleep, as during a slow read. */
  void advance(Duration duration) {
    now = now.plus(duration);
  }

  Duration elapsed() {
    return Duration.between(START, now);
  }

  @Override
  public Instant now() {
    return now;
  }

  @Override
  public void sleep(Duration duration) throws InterruptedException {
    now = now.plus(duration);
    onSleep.run();
  }
}
