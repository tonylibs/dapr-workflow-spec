package io.dws.controller.k8s;

import io.dws.controller.model.DeploymentPlan;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.experimental.UtilityClass;

/** Stands in for Knative, which the mock API server lacks: one Deployment per step revision. */
@UtilityClass
class RevisionDeployments {

  /**
   * As Knative does: it copies the labels of the revision, so also the version's.
   *
   * @return the name of the Deployment
   */
  static String create(
      KubernetesClient client, String namespace, DeploymentPlan plan, String revision) {
    String name = revision + "-deployment";
    client
        .apps()
        .deployments()
        .inNamespace(namespace)
        .resource(
            new DeploymentBuilder()
                .withNewMetadata()
                .withName(name)
                .withNamespace(namespace)
                .withLabels(Labels.forPlan(plan))
                .addToLabels("serving.knative.dev/revision", revision)
                .endMetadata()
                .build())
        .create();
    return name;
  }
}
