package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
import io.dws.controller.compile.WorkflowCompiler;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.StackStatus;
import io.dws.controller.model.WorkflowDetail;
import io.dws.controller.model.WorkflowSummary;
import io.dws.controller.model.WorkflowVersionStatus;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** Deployments of Knative revisions carry a version's labels but are not its orchestrator. */
@QuarkusTest
@WithKubernetesTestServer
class OrchestratorSelectionTest {

  private static final String NAMESPACE = "default";

  @Inject KubernetesClient client;
  @Inject WorkflowCompiler compiler;
  @Inject StackApplier applier;
  @Inject StackReader reader;
  @Inject DaprClient daprClient;

  private DeploymentPlan first;
  private DeploymentPlan second;

  @BeforeEach
  void setUp() {
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    applier.deleteWorkflow("order");
    first = order("1");
    second = order("2");
  }

  @AfterEach
  void cleanCluster() {
    applier.deleteWorkflow("order");
  }

  @Test
  @DisplayName("a rollout keeps a draining version whose step is scaled to zero")
  void rolloutKeepsADrainingVersionWithAnIdleStep() {
    applier.apply(first);
    reportReplicas(first.orchestrator().name(), 1);
    reportReplicas(createRevision(first, "a-00001"), 0);

    applier.apply(second);

    assertStillDraining(first);
  }

  @Test
  @DisplayName("reconcile keeps it too, even if an older controller annotated the revision")
  void reconcileKeepsADrainingVersionWithAnIdleStep() {
    applier.apply(first);
    reportReplicas(first.orchestrator().name(), 1);
    applier.apply(second);
    String revision = createRevision(first, "a-00001");
    annotateAsDraining(revision);
    reportReplicas(revision, 0);

    applier.reconcile();

    assertStillDraining(first);
  }

  @Test
  @DisplayName("a rollout marks only the orchestrator for drain")
  void rolloutDoesNotAnnotateRevisionDeployments() {
    applier.apply(first);
    String revision = createRevision(first, "a-00001");

    applier.apply(second);

    assertThat(StackApplier.isDraining(deployment(first.orchestrator().name()))).isTrue();
    assertThat(StackApplier.isDraining(deployment(revision))).isFalse();
  }

  @Test
  @DisplayName("GET shows one entry per version and the version of the live orchestrator")
  void readsOnlyOrchestrators() {
    applier.apply(first);
    applier.apply(second);
    createRevision(first, "a-00001");
    createRevision(second, "a-00002");

    WorkflowDetail detail = reader.get("order").orElseThrow();

    assertThat(detail.version()).isEqualTo(second.version());
    assertThat(detail.versions())
        .extracting(WorkflowVersionStatus::versionId, WorkflowVersionStatus::draining)
        .containsExactlyInAnyOrder(
            tuple(first.versionId(), true), tuple(second.versionId(), false));
    assertThat(reader.list())
        .containsExactly(new WorkflowSummary("order", second.version(), StackStatus.PENDING));
  }

  @Test
  @DisplayName("GET does not show a workflow that has revision Deployments but no orchestrator")
  void doesNotReadAWorkflowWithoutOrchestrator() {
    createRevision(first, "a-00001");

    assertThat(reader.list()).isEmpty();
    assertThat(reader.get("order")).isEmpty();
  }

  private void assertStillDraining(DeploymentPlan plan) {
    Deployment orchestrator = deployment(plan.orchestrator().name());
    assertThat(orchestrator).as("the orchestrator still runs").isNotNull();
    assertThat(StackApplier.isDraining(orchestrator)).isTrue();
    assertThat(client.configMaps().inNamespace(NAMESPACE).withName(plan.definitionResource()).get())
        .isNotNull();
    verify(daprClient, never())
        .publishEvent(
            anyString(),
            anyString(),
            argThat(
                event ->
                    event instanceof Map<?, ?> body
                        && "io.dws.deployment.collected".equals(body.get("type"))));
  }

  private String createRevision(DeploymentPlan plan, String revision) {
    return RevisionDeployments.create(client, NAMESPACE, plan, revision);
  }

  private Deployment deployment(String name) {
    return client.apps().deployments().inNamespace(NAMESPACE).withName(name).get();
  }

  private void reportReplicas(String name, int replicas) {
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(name)
        .editStatus(
            live ->
                new DeploymentBuilder(live)
                    .withNewStatus()
                    .withReplicas(replicas)
                    .endStatus()
                    .build());
  }

  private void annotateAsDraining(String name) {
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(name)
        .edit(
            live ->
                new DeploymentBuilder(live)
                    .editMetadata()
                    .addToAnnotations(Labels.DRAIN, "true")
                    .endMetadata()
                    .build());
  }

  private DeploymentPlan order(String version) {
    return compiler.compile(
        """
        document:
          dsl: '1.0.0'
          namespace: default
          name: order
          version: '%s.0.0'
        do:
          - a:
              call: http
              with:
                method: get
                endpoint: http://backend.local/
        """
            .formatted(version));
  }
}
