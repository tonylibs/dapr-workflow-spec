package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.experimental.UtilityClass;
import org.cdk8s.Chart;
import org.cdk8s.Testing;

/** Turns cdk8s charts into dynamic resources and applies them. */
@UtilityClass
class DynamicResources {

  /** The first (and only) object of a single-construct chart. */
  static GenericKubernetesResource fromChart(Chart chart) {
    Object manifest = Testing.synth(chart).get(0);
    return Serialization.jsonMapper().convertValue(manifest, GenericKubernetesResource.class);
  }

  static void apply(
      KubernetesClient client,
      String namespace,
      ResourceDefinitionContext context,
      GenericKubernetesResource resource) {
    client
        .genericKubernetesResources(context)
        .inNamespace(namespace)
        .resource(resource)
        .createOr(NonDeletingOperation::update);
  }
}
