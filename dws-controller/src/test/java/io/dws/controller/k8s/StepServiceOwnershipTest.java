package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
import io.dws.controller.compile.WorkflowCompiler;
import io.dws.controller.model.DeploymentPlan;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** Two workflows whose tasks share a name want the same Knative Service and access policy. */
@QuarkusTest
@WithKubernetesTestServer
class StepServiceOwnershipTest {

  private static final String NAMESPACE = "default";
  private static final String STEP = "check-inventory";
  private static final String POLICY = STEP + "-wap";

  @Inject KubernetesClient client;
  @Inject WorkflowCompiler compiler;
  @Inject StackApplier applier;
  @Inject DaprClient daprClient;

  @BeforeEach
  void mockEvents() {
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    cleanCluster();
  }

  @AfterEach
  void cleanCluster() {
    applier.deleteWorkflow("order");
    applier.deleteWorkflow("billing");
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName(STEP)
        .delete();
  }

  @Test
  @DisplayName("a step name that another workflow owns is refused before anything is written")
  void refusesAnotherWorkflowsStep() {
    applier.apply(workflow("order", "/v1"));
    GenericKubernetesResource service = service();
    GenericKubernetesResource policy = policy();

    for (int attempt = 1; attempt <= 2; attempt++) {
      assertRefused(workflow("billing", "/v1"), "belongs to workflow 'order'");

      assertThat(service()).isEqualTo(service);
      assertThat(policy()).isEqualTo(policy);
      assertThat(resourcesOf("billing")).isEmpty();
    }
  }

  @Test
  @DisplayName("every taken step name is reported at once")
  void reportsEveryConflict() {
    applier.apply(compiler.compile(twoSteps("order")));

    assertThatThrownBy(() -> applier.apply(compiler.compile(twoSteps("billing"))))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessage(
            "Step services cannot be deployed: Service 'check-inventory' belongs to workflow"
                + " 'order'; Service 'charge-payment' belongs to workflow 'order'");
  }

  @Test
  @DisplayName("the owner redeploys and rolls out new versions over its own step")
  void ownerKeepsDeploying() {
    DeploymentPlan first = workflow("order", "/v1");
    applier.apply(first);
    assertRefused(workflow("billing", "/v1"), "belongs to workflow 'order'");

    applier.apply(first);
    assertThat(service().getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "order")
        .containsEntry(Labels.VERSION, first.versionId());

    DeploymentPlan next = workflow("order", "/v2");
    applier.apply(next);
    assertThat(next.versionId()).isNotEqualTo(first.versionId());
    assertThat(service().getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "order")
        .containsEntry(Labels.VERSION, next.versionId());
  }

  @Test
  @DisplayName("deleting the refused workflow keeps the owner's step")
  void deletingTheRefusedWorkflowKeepsTheStep() {
    applier.apply(workflow("order", "/v1"));
    assertRefused(workflow("billing", "/v1"), "belongs to workflow 'order'");

    assertThat(applier.deleteWorkflow("billing")).isFalse();

    assertThat(service()).isNotNull();
    assertThat(policy()).isNotNull();
  }

  @Test
  @DisplayName("deleting the owner frees the name")
  void deletingTheOwnerFreesTheName() {
    applier.apply(workflow("order", "/v1"));
    assertRefused(workflow("billing", "/v1"), "belongs to workflow 'order'");

    applier.deleteWorkflow("order");
    applier.apply(workflow("billing", "/v1"));

    assertThat(service().getMetadata().getLabels()).containsEntry(Labels.WORKFLOW, "billing");
    assertThat(policy().getMetadata().getLabels()).containsEntry(Labels.WORKFLOW, "billing");
  }

  @Test
  @DisplayName("a dropped step keeps its name taken until its version is collected")
  void collectingTheOldVersionFreesTheName() {
    DeploymentPlan withStep = workflow("order", "/v1");
    applier.apply(withStep);
    applier.apply(compiler.compile(definition("order") + step("chargePayment", "/v1")));
    assertRefused(workflow("billing", "/v1"), "belongs to workflow 'order'");

    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(withStep.orchestrator().name())
        .editStatus(
            deployment ->
                new DeploymentBuilder(deployment)
                    .withNewStatus()
                    .withReplicas(0)
                    .endStatus()
                    .build());
    applier.reconcile();
    applier.apply(workflow("billing", "/v1"));

    assertThat(service().getMetadata().getLabels()).containsEntry(Labels.WORKFLOW, "billing");
  }

  @Test
  @DisplayName("a workflow whose step was taken over earlier does not take it back")
  void doesNotTakeBackAnEarlierTakeover() {
    DeploymentPlan order = workflow("order", "/v1");
    applier.apply(order);
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName(STEP)
        .edit(
            live -> {
              live.getMetadata().getLabels().put(Labels.WORKFLOW, "billing");
              return live;
            });
    GenericKubernetesResource takenOver = service();

    assertRefused(order, "belongs to workflow 'billing'");
    assertRefused(workflow("order", "/v2"), "belongs to workflow 'billing'");

    assertThat(service()).isEqualTo(takenOver);
  }

  @Test
  @DisplayName("a Service the controller does not manage is not overwritten")
  void refusesAnUnmanagedService() {
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .resource(
            new GenericKubernetesResourceBuilder()
                .withApiVersion("serving.knative.dev/v1")
                .withKind("Service")
                .withNewMetadata()
                .withName(STEP)
                .withNamespace(NAMESPACE)
                .endMetadata()
                .build())
        .create();
    GenericKubernetesResource unmanaged = service();

    assertRefused(workflow("order", "/v1"), "is not managed by dws-controller");

    assertThat(service()).isEqualTo(unmanaged);
    assertThat(resourcesOf("order")).isEmpty();
  }

  private void assertRefused(DeploymentPlan plan, String reason) {
    assertThatThrownBy(() -> applier.apply(plan))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessage("Step services cannot be deployed: Service 'check-inventory' " + reason);
  }

  private DeploymentPlan workflow(String name, String path) {
    return compiler.compile(definition(name) + step("checkInventory", path));
  }

  private static String twoSteps(String name) {
    return definition(name) + step("checkInventory", "/v1") + step("chargePayment", "/v1");
  }

  private static String definition(String name) {
    return """
        document:
          dsl: '1.0.0'
          namespace: default
          name: %s
          version: '1.0.0'
        do:
        """
        .formatted(name);
  }

  private static String step(String task, String path) {
    return """
          - %s:
              call: http
              with:
                method: get
                endpoint: http://backend.local%s
        """
        .formatted(task, path);
  }

  private GenericKubernetesResource service() {
    return get(ResourceContexts.KNATIVE_SERVICE, STEP);
  }

  private GenericKubernetesResource policy() {
    return get(ResourceContexts.WORKFLOW_ACCESS_POLICY, POLICY);
  }

  private GenericKubernetesResource get(ResourceDefinitionContext context, String name) {
    return client.genericKubernetesResources(context).inNamespace(NAMESPACE).withName(name).get();
  }

  /** Every object labelled with the workflow, whatever its kind. */
  private List<String> resourcesOf(String workflow) {
    Map<String, String> labels = Labels.workflow(workflow);
    Stream<HasMetadata> dynamic =
        Stream.of(
                ResourceContexts.KNATIVE_SERVICE,
                ResourceContexts.WORKFLOW_ACCESS_POLICY,
                ResourceContexts.DAPR_COMPONENT,
                ResourceContexts.DAPR_HTTP_ENDPOINT,
                ResourceContexts.DAPR_CONFIGURATION)
            .flatMap(
                context ->
                    client
                        .genericKubernetesResources(context)
                        .inNamespace(NAMESPACE)
                        .withLabels(labels)
                        .list()
                        .getItems()
                        .stream());
    Stream<HasMetadata> typed =
        Stream.concat(
            client
                .configMaps()
                .inNamespace(NAMESPACE)
                .withLabels(labels)
                .list()
                .getItems()
                .stream(),
            client
                .apps()
                .deployments()
                .inNamespace(NAMESPACE)
                .withLabels(labels)
                .list()
                .getItems()
                .stream());
    return Stream.concat(dynamic, typed)
        .map(resource -> resource.getKind() + "/" + resource.getMetadata().getName())
        .toList();
  }
}
