package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import java.util.Map;
import java.util.Optional;
import lombok.experimental.UtilityClass;

/**
 * Who a live Knative Service belongs to. Its name is an app ID, shared by every version and
 * workflow of the namespace, by steps and expression functions alike.
 */
@UtilityClass
class ServiceOwners {

  /** Why the Service may not become an expression function of {@code workflow}; empty if it may. */
  static Optional<String> refuseFunction(GenericKubernetesResource service, String workflow) {
    Map<String, String> labels = labels(service);
    return refuseOwner(labels, workflow)
        .or(
            () ->
                isFunction(labels)
                    ? Optional.empty()
                    : Optional.of("is a step of workflow '" + workflow + "'"));
  }

  /** Why the Service may not become a step of {@code workflow}; empty if it may. */
  static Optional<String> refuseStep(GenericKubernetesResource service, String workflow) {
    Map<String, String> labels = labels(service);
    return isManaged(labels) && isFunction(labels)
        ? Optional.of("is an expression function of workflow '" + labels.get(Labels.WORKFLOW) + "'")
        : refuseOwner(labels, workflow);
  }

  private static Optional<String> refuseOwner(Map<String, String> labels, String workflow) {
    if (!isManaged(labels)) {
      return Optional.of("is not managed by " + Labels.MANAGED_BY_VALUE);
    }
    String owner = labels.get(Labels.WORKFLOW);
    return workflow.equals(owner)
        ? Optional.empty()
        : Optional.of("belongs to workflow '" + owner + "'");
  }

  private static boolean isManaged(Map<String, String> labels) {
    return Labels.MANAGED_BY_VALUE.equals(labels.get(Labels.MANAGED_BY));
  }

  private static boolean isFunction(Map<String, String> labels) {
    return Labels.STEP_TYPE_JQ.equals(labels.get(Labels.STEP_TYPE));
  }

  private static Map<String, String> labels(GenericKubernetesResource service) {
    return Optional.ofNullable(service.getMetadata().getLabels()).orElseGet(Map::of);
  }
}
