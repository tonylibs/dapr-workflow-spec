package io.dws.controller.k8s;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.experimental.UtilityClass;

/** Every kind of resource a deploy creates. A new kind must be added here to be collected. */
@UtilityClass
class ManagedResources {

  private static final List<ResourceDefinitionContext> DYNAMIC_KINDS =
      List.of(
          ResourceContexts.KNATIVE_SERVICE,
          ResourceContexts.WORKFLOW_ACCESS_POLICY,
          ResourceContexts.DAPR_COMPONENT,
          ResourceContexts.DAPR_HTTP_ENDPOINT,
          ResourceContexts.DAPR_CONFIGURATION);

  /**
   * On the Deployment Knative creates for a revision. Knative copies the labels of the revision
   * onto it, so the labels of the controller select it too.
   */
  private static final String KNATIVE_REVISION = "serving.knative.dev/revision";

  /**
   * What deploys wrote. Reads the orchestrator Deployments last, so that a version is not missed
   * because it was just finished.
   */
  static List<HasMetadata> list(
      KubernetesClient client, String namespace, Map<String, String> selector) {
    List<HasMetadata> resources = new ArrayList<>();
    for (ResourceDefinitionContext kind : DYNAMIC_KINDS) {
      resources.addAll(
          client
              .genericKubernetesResources(kind)
              .inNamespace(namespace)
              .withLabels(selector)
              .list()
              .getItems());
    }
    resources.addAll(
        client.configMaps().inNamespace(namespace).withLabels(selector).list().getItems());
    resources.addAll(orchestrators(client, namespace, selector));
    return resources;
  }

  /**
   * The orchestrator Deployments, one per version, without the Deployments of Knative revisions.
   */
  static List<Deployment> orchestrators(
      KubernetesClient client, String namespace, Map<String, String> selector) {
    return client
        .apps()
        .deployments()
        .inNamespace(namespace)
        .withLabels(selector)
        .withoutLabel(KNATIVE_REVISION)
        .list()
        .getItems();
  }

  static void delete(KubernetesClient client, String namespace, Map<String, String> selector) {
    client.configMaps().inNamespace(namespace).withLabels(selector).delete();
    client.apps().deployments().inNamespace(namespace).withLabels(selector).delete();
    for (ResourceDefinitionContext kind : DYNAMIC_KINDS) {
      client.genericKubernetesResources(kind).inNamespace(namespace).withLabels(selector).delete();
    }
  }
}
