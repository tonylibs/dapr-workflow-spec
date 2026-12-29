package io.dws.controller.k8s;

import io.dws.controller.compile.jq.ExpressionSite;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Waits until every function of a version is ready, under one deadline. A function that stays
 * {@code Ready=False} for longer than the grace period fails the wait at once; a shorter {@code
 * False} (unschedulable pod, one sidecar crash) is tolerated. A Service that another version has
 * taken over ends the wait, since its status no longer says anything about this one.
 */
class FunctionReadinessGate {

  /** Covers a second start attempt: the kubelet's first back-off is 10 s. */
  static final Duration GRACE_PERIOD = Duration.ofSeconds(15);

  static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

  private final DeployClock clock;
  private final Duration timeout;
  private final String serviceAccount;
  private final Optional<String> appTokenSecret;

  FunctionReadinessGate(
      DeployClock clock, Duration timeout, String serviceAccount, Optional<String> appTokenSecret) {
    this.clock = clock;
    this.timeout = timeout;
    this.serviceAccount = serviceAccount;
    this.appTokenSecret = appTokenSecret;
  }

  /**
   * @param versionId the version the Services must still be labelled with
   * @param read the current Knative Service of an app ID
   * @throws ExpressionFunctionNotReadyException naming the functions that failed, or, at the
   *     deadline, those that are not ready
   * @throws ExpressionFunctionConflictException when another version has taken a Service over
   */
  void await(
      String versionId,
      List<ExpressionFunction> functions,
      Function<String, Optional<GenericKubernetesResource>> read) {
    Instant deadline = clock.now().plus(timeout);
    Map<String, Instant> failingSince = new HashMap<>();
    while (true) {
      Map<ExpressionFunction, FunctionStatus> notReady = notReady(versionId, functions, read);
      if (notReady.isEmpty()) {
        return;
      }
      Instant now = clock.now();
      Map<ExpressionFunction, FunctionStatus> failed = failed(notReady, failingSince, now);
      if (!failed.isEmpty()) {
        throw ExpressionFunctionNotReadyException.failed(
            "Expression functions failed to start: " + describe(failed, false));
      }
      if (!now.isBefore(deadline)) {
        throw ExpressionFunctionNotReadyException.timedOut(
            "Expression functions were not ready within "
                + timeout.toSeconds()
                + "s: "
                + describe(notReady, true)
                + appTokenHint());
      }
      pause(Duration.between(now, deadline));
    }
  }

  private static Map<ExpressionFunction, FunctionStatus> notReady(
      String versionId,
      List<ExpressionFunction> functions,
      Function<String, Optional<GenericKubernetesResource>> read) {
    Map<ExpressionFunction, FunctionStatus> notReady = new LinkedHashMap<>();
    for (ExpressionFunction function : functions) {
      Optional<GenericKubernetesResource> service = read.apply(function.site().appId());
      service.ifPresent(current -> requireVersion(current, versionId, function));
      FunctionStatus status = FunctionStatus.of(service);
      if (status.state() != FunctionStatus.State.READY) {
        notReady.put(function, status);
      }
    }
    return notReady;
  }

  private static void requireVersion(
      GenericKubernetesResource service, String versionId, ExpressionFunction function) {
    String current =
        Optional.ofNullable(service.getMetadata().getLabels())
            .map(labels -> labels.get(Labels.VERSION))
            .orElse(null);
    if (!versionId.equals(current)) {
      throw new ExpressionFunctionConflictException(
          "Expression functions were superseded: "
              + function.site().subject()
              + ": Service '"
              + function.site().appId()
              + "' now belongs to version '"
              + current
              + "'");
    }
  }

  /** Tracks how long each function has been failing and returns those past the grace period. */
  private static Map<ExpressionFunction, FunctionStatus> failed(
      Map<ExpressionFunction, FunctionStatus> notReady,
      Map<String, Instant> failingSince,
      Instant now) {
    Map<ExpressionFunction, FunctionStatus> failed = new LinkedHashMap<>();
    failingSince
        .keySet()
        .retainAll(
            notReady.entrySet().stream()
                .filter(entry -> entry.getValue().state() == FunctionStatus.State.FAILING)
                .map(entry -> entry.getKey().site().appId())
                .toList());
    notReady.forEach(
        (function, status) -> {
          if (status.state() == FunctionStatus.State.FAILING) {
            Instant since = failingSince.computeIfAbsent(function.site().appId(), id -> now);
            if (Duration.between(since, now).compareTo(GRACE_PERIOD) > 0) {
              failed.put(function, status);
            }
          }
        });
    return failed;
  }

  private String describe(Map<ExpressionFunction, FunctionStatus> functions, boolean atDeadline) {
    return FunctionMessages.list(
        functions.entrySet().stream()
            .map(
                entry ->
                    entry.getKey().site().subject()
                        + ": "
                        + entry.getValue().reason()
                        + (atDeadline ? secretHint(entry.getKey().site()) : ""))
            .toList());
  }

  /**
   * Knative never reports a {@code dws-jq} that gives up reading a secret (every condition stays
   * Unknown), so the likely cause is named here. Secret names only, never values.
   */
  private String secretHint(ExpressionSite site) {
    if (site.secrets().isEmpty()) {
      return "";
    }
    String names =
        site.secrets().stream().map(name -> "'" + name + "'").collect(Collectors.joining(", "));
    return " (reads Secrets "
        + names
        + "; they must exist and be readable by ServiceAccount '"
        + serviceAccount
        + "')";
  }

  /** A pod whose app token Secret is missing never starts, and Knative does not report that. */
  private String appTokenHint() {
    return appTokenSecret
        .map(name -> "; every function also needs key 'token' of Secret '" + name + "'")
        .orElse("");
  }

  private void pause(Duration remaining) {
    try {
      clock.sleep(remaining.compareTo(POLL_INTERVAL) < 0 ? remaining : POLL_INTERVAL);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while waiting for expression functions", e);
    }
  }
}
