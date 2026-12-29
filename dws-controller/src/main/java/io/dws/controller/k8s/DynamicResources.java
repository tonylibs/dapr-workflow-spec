package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.experimental.UtilityClass;
import org.cdk8s.Chart;
import org.cdk8s.Testing;

/** Turns cdk8s charts into dynamic resources and applies them. */
@UtilityClass
class DynamicResources {

  /** Set by Knative Serving's webhook, never by the controller; an update must keep them. */
  private static final List<String> KNATIVE_USER_INFO_ANNOTATIONS =
      List.of("serving.knative.dev/creator", "serving.knative.dev/lastModifier");

  /** The first (and only) object of a single-construct chart. */
  static GenericKubernetesResource fromChart(Chart chart) {
    Object manifest = Testing.synth(chart).get(0);
    return Serialization.jsonMapper().convertValue(manifest, GenericKubernetesResource.class);
  }

  /**
   * Creates or fully replaces a resource. A Knative Service first gets the user-info annotations
   * Knative's webhook stamped on the live object: the webhook rejects an update that drops or
   * changes {@code creator} (and {@code lastModifier} when the spec is unchanged), so re-posting a
   * definition or rolling a version over a kept Service would otherwise fail.
   */
  static void apply(
      KubernetesClient client,
      String namespace,
      ResourceDefinitionContext context,
      GenericKubernetesResource resource) {
    if (context == ResourceContexts.KNATIVE_SERVICE) {
      Optional.ofNullable(
              client
                  .genericKubernetesResources(context)
                  .inNamespace(namespace)
                  .withName(resource.getMetadata().getName())
                  .get())
          .map(live -> live.getMetadata().getAnnotations())
          .ifPresent(live -> carryKnativeUserInfo(live, resource));
    }
    client
        .genericKubernetesResources(context)
        .inNamespace(namespace)
        .resource(resource)
        .createOr(NonDeletingOperation::update);
  }

  private static void carryKnativeUserInfo(
      Map<String, String> live, GenericKubernetesResource service) {
    Map<String, String> annotations =
        new LinkedHashMap<>(
            Optional.ofNullable(service.getMetadata().getAnnotations()).orElseGet(Map::of));
    for (String key : KNATIVE_USER_INFO_ANNOTATIONS) {
      Optional.ofNullable(live.get(key)).ifPresent(value -> annotations.put(key, value));
    }
    service.getMetadata().setAnnotations(annotations);
  }
}
