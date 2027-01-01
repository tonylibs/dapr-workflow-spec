package io.dws.controller.k8s;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.time.Instant;

/** Time as the deploy path sees it, a bean so tests can wait without sleeping. */
@ApplicationScoped
public class DeployClock {

  public Instant now() {
    return Instant.now();
  }

  public void sleep(Duration duration) throws InterruptedException {
    Thread.sleep(duration.toMillis());
  }
}
