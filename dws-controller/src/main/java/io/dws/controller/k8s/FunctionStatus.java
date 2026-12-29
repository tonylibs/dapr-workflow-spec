package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * What one read of a function's Knative Service says about its latest revision.
 *
 * @param state ready, reporting {@code Ready=False}, or not known yet
 * @param reason why it is not ready; empty when ready
 */
record FunctionStatus(State state, String reason) {

  enum State {
    READY,
    FAILING,
    PENDING
  }

  /** Longest reason kept. The end is kept: a crashed container's reason is the end of its log. */
  static final int MAX_REASON_LENGTH = 1024;

  private static final String NO_STATUS = "no status was reported";

  static FunctionStatus of(Optional<GenericKubernetesResource> service) {
    return service.map(FunctionStatus::read).orElseGet(() -> pending(NO_STATUS));
  }

  private static FunctionStatus read(GenericKubernetesResource service) {
    if (!(service.getAdditionalProperties().get("status") instanceof Map<?, ?> status)) {
      return pending(NO_STATUS);
    }
    Optional<Map<?, ?>> ready = condition(status, "Ready");
    if (ready.isEmpty()) {
      return pending(NO_STATUS);
    }
    if (!describesLatestSpec(service, status)) {
      return pending("the status does not describe the latest generation yet");
    }
    Map<?, ?> condition = ready.get();
    return switch (String.valueOf(condition.get("status"))) {
      case "True" -> new FunctionStatus(State.READY, "");
      case "False" -> new FunctionStatus(State.FAILING, reason(status, condition));
      default -> pending(reason(status, condition));
    };
  }

  private static boolean describesLatestSpec(GenericKubernetesResource service, Map<?, ?> status) {
    return status.get("observedGeneration") instanceof Number observed
        && Objects.equals(service.getMetadata().getGeneration(), observed.longValue());
  }

  private static Optional<Map<?, ?>> condition(Map<?, ?> status, String type) {
    if (!(status.get("conditions") instanceof List<?> conditions)) {
      return Optional.empty();
    }
    for (Object condition : conditions) {
      if (condition instanceof Map<?, ?> map && type.equals(map.get("type"))) {
        return Optional.of(map);
      }
    }
    return Optional.empty();
  }

  /**
   * The cause sits on {@code ConfigurationsReady} (a crashed container's log, say); {@code Ready}
   * only summarizes it as "does not have any ready Revision".
   */
  private static String reason(Map<?, ?> status, Map<?, ?> ready) {
    String reason =
        condition(status, "ConfigurationsReady")
            .filter(cause -> !"True".equals(cause.get("status")))
            .flatMap(cause -> text(cause, "message"))
            .or(() -> text(ready, "message"))
            .or(() -> text(ready, "reason"))
            .orElse("no reason was reported");
    return reason.length() <= MAX_REASON_LENGTH
        ? reason
        : "..." + reason.substring(reason.length() - MAX_REASON_LENGTH);
  }

  private static Optional<String> text(Map<?, ?> condition, String field) {
    return Optional.ofNullable(condition.get(field))
        .map(value -> value.toString().strip())
        .filter(value -> !value.isEmpty());
  }

  private static FunctionStatus pending(String reason) {
    return new FunctionStatus(State.PENDING, reason);
  }
}
