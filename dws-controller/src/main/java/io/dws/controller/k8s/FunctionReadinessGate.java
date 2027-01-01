package io.dws.controller.k8s;

import io.dws.controller.compile.jq.ExpressionSite;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.net.HttpURLConnection;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;

/**
 * Waits until every function of a version is ready, under one deadline. A function that stays
 * {@code Ready=False} for longer than the grace period fails the wait at once; a shorter {@code
 * False} (unschedulable pod, one sidecar crash) is tolerated. A Service that another version has
 * taken over ends the wait, since its status no longer says anything about this one.
 *
 * <p>Reading the Services counts towards the deadline: a status that arrives after it is ignored.
 */
@Slf4j
class FunctionReadinessGate {

  /** Covers a second start attempt: the kubelet's first back-off is 10 s. */
  static final Duration GRACE_PERIOD = Duration.ofSeconds(15);

  static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

  private static final int TOO_MANY_REQUESTS = 429;

  private static final FunctionStatus UNREAD =
      new FunctionStatus(FunctionStatus.State.PENDING, "its status could not be read in time");

  /** Reads the current Knative Service of an app ID. */
  @FunctionalInterface
  interface ServiceReader {

    /**
     * @param limit how long the read may take
     */
    Optional<GenericKubernetesResource> read(String appId, Duration limit);
  }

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
   * @throws ExpressionFunctionNotReadyException naming the functions that failed, or, at the
   *     deadline, those that are not ready
   * @throws ExpressionFunctionConflictException when another version has taken a Service over
   */
  void await(String versionId, List<ExpressionFunction> functions, ServiceReader reader) {
    Instant deadline = clock.now().plus(timeout);
    Map<String, Instant> failingSince = new HashMap<>();
    Map<ExpressionFunction, FunctionStatus> statuses = new LinkedHashMap<>();
    while (true) {
      for (ExpressionFunction function : functions) {
        FunctionStatus last = statuses.getOrDefault(function, UNREAD);
        statuses.put(
            function, read(versionId, function, reader, deadline).orElseGet(() -> unread(last)));
      }
      Map<ExpressionFunction, FunctionStatus> notReady = notReady(statuses);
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

  /** The function's status, or empty when it could not be read before the deadline. */
  private Optional<FunctionStatus> read(
      String versionId, ExpressionFunction function, ServiceReader reader, Instant deadline) {
    Duration remaining = Duration.between(clock.now(), deadline);
    if (!remaining.isPositive()) {
      return Optional.empty();
    }
    Optional<GenericKubernetesResource> service;
    try {
      service = reader.read(function.site().appId(), remaining);
    } catch (KubernetesClientException e) {
      if (!isTransient(e)) {
        throw e;
      }
      log.debug("Could not read Service {}, polling again", function.site().appId(), e);
      return Optional.empty();
    }
    if (clock.now().isAfter(deadline)) {
      return Optional.empty();
    }
    service.ifPresent(current -> requireVersion(current, versionId, function));
    return Optional.of(FunctionStatus.of(service));
  }

  /** No answer (no HTTP code, as for a timeout), an overloaded API server, or a server error. */
  private static boolean isTransient(KubernetesClientException e) {
    return e.getCode() <= 0
        || e.getCode() == TOO_MANY_REQUESTS
        || e.getCode() >= HttpURLConnection.HTTP_INTERNAL_ERROR;
  }

  /** Keeps the last known reason, but an old {@code Ready} does not count as ready now. */
  private static FunctionStatus unread(FunctionStatus last) {
    return last.state() == FunctionStatus.State.READY ? UNREAD : last;
  }

  private static Map<ExpressionFunction, FunctionStatus> notReady(
      Map<ExpressionFunction, FunctionStatus> statuses) {
    Map<ExpressionFunction, FunctionStatus> notReady = new LinkedHashMap<>(statuses);
    notReady.values().removeIf(status -> status.state() == FunctionStatus.State.READY);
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
