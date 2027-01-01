package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
import io.dws.controller.compile.WorkflowCompiler;
import io.dws.controller.model.DeploymentPlan;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** A deploy that fails before its orchestrator Deployment exists leaves nothing behind for good. */
@QuarkusTest
@WithKubernetesTestServer
class UndeployedVersionCollectionTest {

  private static final String NAMESPACE = "default";

  @Inject KubernetesClient client;
  @Inject WorkflowCompiler compiler;
  @Inject StackApplier applier;
  @Inject DaprClient daprClient;

  /** How far the controller's clock is ahead of the cluster's timestamps. */
  private Duration ahead = Duration.ofHours(1);

  /** Runs when a deploy has written its steps and is about to write its orchestrator. */
  private Runnable beforeOrchestrator = () -> {};

  @BeforeEach
  void setUp() {
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    cleanCluster();
    QuarkusMock.installMockForType(
        new DeployClock() {
          @Override
          public Instant now() {
            return Instant.now().plus(ahead);
          }
        },
        DeployClock.class);
    QuarkusMock.installMockForType(
        new StackSynthesizer() {
          @Override
          public Deployment orchestratorDeployment(
              DeploymentPlan plan,
              String namespace,
              String serviceAccount,
              ObservabilitySettings settings,
              String logFormat) {
            beforeOrchestrator.run();
            return super.orchestratorDeployment(
                plan, namespace, serviceAccount, settings, logFormat);
          }
        },
        StackSynthesizer.class);
  }

  @AfterEach
  void cleanCluster() {
    applier.deleteWorkflow("order");
    applier.deleteWorkflow("billing");
  }

  @Test
  @DisplayName("the steps of a version that was never deployed are collected and their names freed")
  void collectsTheStepsOfAFailedVersion() {
    DeploymentPlan first = workflow("order", "1", "a");
    applier.apply(first);
    DeploymentPlan failed = workflow("order", "2", "a", "b");
    failToApply(failed);
    DeploymentPlan third = workflow("order", "3", "a");
    applier.apply(third);
    drained(first);
    assertThat(service("b")).as("left behind by the failed deploy").isNotNull();

    applier.reconcile();

    assertThat(service("b")).isNull();
    assertThat(policy("b")).isNull();
    assertThat(resourcesOf("order", failed.versionId())).isEmpty();
    assertThat(resourcesOf("order", first.versionId())).isEmpty();
    assertThat(version(service("a"))).isEqualTo(third.versionId());
    assertThat(version(policy("a"))).isEqualTo(third.versionId());

    applier.apply(workflow("billing", "1", "b"));
    assertThat(service("b").getMetadata().getLabels()).containsEntry(Labels.WORKFLOW, "billing");
  }

  @Test
  @DisplayName("a workflow whose first deploy failed does not keep its step names")
  void collectsAWorkflowThatWasNeverDeployed() {
    failToApply(workflow("order", "1", "a"));

    applier.reconcile();

    assertThat(resourcesOf("order")).isEmpty();
  }

  @Test
  @DisplayName("a deploy of the same workflow that is still running keeps its resources")
  void keepsARunningDeploy() {
    applier.apply(workflow("order", "1", "a"));
    DeploymentPlan running = workflow("order", "2", "a", "b");
    DeploymentPlan overlapping = workflow("order", "3", "a");

    beforeOrchestrator =
        () -> {
          beforeOrchestrator = () -> {};
          onAnotherThread(
              () -> {
                applier.apply(overlapping);
                applier.reconcile();
              });
          assertThat(version(service("b"))).isEqualTo(running.versionId());
          assertThat(version(policy("b"))).isEqualTo(running.versionId());
          assertThat(definition(running)).isNotNull();
        };
    applier.apply(running);
    applier.reconcile();

    assertThat(version(service("b"))).isEqualTo(running.versionId());
    assertThat(version(policy("b"))).isEqualTo(running.versionId());
    assertThat(definition(running)).isNotNull();
    assertThat(deployment(running)).isNotNull();
  }

  @Test
  @DisplayName("a deploy that fails after an overlapping one finished is collected later")
  void collectsARunningDeployOnceItFailed() {
    applier.apply(workflow("order", "1", "a"));
    DeploymentPlan failed = workflow("order", "2", "b");

    beforeOrchestrator =
        () -> {
          beforeOrchestrator = () -> {};
          onAnotherThread(() -> applier.apply(workflow("order", "3", "a")));
          throw new IllegalStateException("API server gone");
        };
    assertThatThrownBy(() -> applier.apply(failed)).hasMessage("API server gone");
    applier.reconcile();

    assertThat(resourcesOf("order", failed.versionId())).isEmpty();
  }

  @Test
  @DisplayName("resources written moments ago are kept: another controller may be deploying them")
  void keepsRecentResources() {
    ahead = Duration.ZERO;
    failToApply(workflow("order", "1", "a"));

    applier.reconcile();
    assertThat(service("a")).isNotNull();

    ahead = Duration.ofHours(1);
    applier.reconcile();
    assertThat(service("a")).isNull();
  }

  @Test
  @DisplayName("the active version keeps a step that a failed deploy relabelled")
  void keepsAStepOfTheActiveVersion() {
    applier.apply(workflow("order", "1", "a"));
    DeploymentPlan failed = workflow("order", "2", "a", "b");
    failToApply(failed);
    List<String> leftovers = resourcesOf("order", failed.versionId());

    applier.reconcile();

    assertThat(version(service("a"))).isEqualTo(failed.versionId());
    assertThat(resourcesOf("order", failed.versionId()))
        .as("the step still needs what it was deployed with")
        .isEqualTo(leftovers);
  }

  @Test
  @DisplayName("a draining version keeps a step that a failed deploy relabelled")
  void keepsAStepOfADrainingVersion() {
    DeploymentPlan draining = workflow("order", "1", "a", "c");
    applier.apply(draining);
    DeploymentPlan failed = workflow("order", "2", "a", "b", "c");
    failToApply(failed);
    applier.apply(workflow("order", "3", "a"));

    applier.reconcile();
    assertThat(version(service("c"))).isEqualTo(failed.versionId());
    assertThat(version(policy("c"))).isEqualTo(failed.versionId());

    drained(draining);
    applier.reconcile();
    assertThat(service("c")).isNull();
    assertThat(service("b")).isNull();
    assertThat(service("a")).isNotNull();
  }

  @Test
  @DisplayName("a policy that only its step's Service left behind is kept for the active version")
  void keepsThePolicyOfAStepInUse() {
    applier.apply(workflow("order", "1", "a"));
    DeploymentPlan failed = workflow("order", "2", "a");
    failToApply(failed);
    relabel(ResourceContexts.KNATIVE_SERVICE, "a", "v3");

    applier.reconcile();

    assertThat(policy("a")).isNotNull();
    assertThat(service("a")).isNotNull();
  }

  @Test
  @DisplayName("nothing is collected next to a Deployment that does not say which steps it uses")
  void keepsEverythingNextToAnOlderDeployment() {
    DeploymentPlan older = workflow("order", "1", "a");
    applier.apply(older);
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(older.orchestrator().name())
        .edit(
            live -> {
              live.getMetadata().getAnnotations().remove(Labels.SERVICES);
              return live;
            });
    failToApply(workflow("order", "2", "b"));

    applier.reconcile();
    assertThat(service("b")).isNotNull();

    applier.apply(older);
    applier.reconcile();
    assertThat(service("b")).isNull();
  }

  @Test
  @DisplayName("the Deployments Knative creates for step revisions do not count as orchestrators")
  void ignoresTheDeploymentsOfRevisions() {
    DeploymentPlan active = workflow("order", "1", "a");
    applier.apply(active);
    createRevisionDeployment(active, "a");
    DeploymentPlan failed = workflow("order", "2", "b");
    failToApply(failed);
    createRevisionDeployment(failed, "b");

    applier.reconcile();

    assertThat(resourcesOf("order", failed.versionId())).isEmpty();
    assertThat(version(service("a"))).isEqualTo(active.versionId());
  }

  @Test
  @DisplayName("a version that was never deployed is collected without an event")
  void publishesNoEvent() {
    failToApply(workflow("order", "1", "a"));
    clearInvocations(daprClient);

    applier.reconcile();

    assertThat(resourcesOf("order")).isEmpty();
    verifyNoInteractions(daprClient);
  }

  private void failToApply(DeploymentPlan plan) {
    beforeOrchestrator =
        () -> {
          throw new IllegalStateException("API server gone");
        };
    assertThatThrownBy(() -> applier.apply(plan)).hasMessage("API server gone");
    beforeOrchestrator = () -> {};
    assertThat(deployment(plan)).isNull();
  }

  private static void onAnotherThread(Runnable action) {
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      executor.submit(action).get(30, TimeUnit.SECONDS);
    } catch (Exception e) {
      throw new AssertionError("the overlapping action failed", e);
    }
  }

  /** As Knative does: it copies the labels of the revision, so also the version's. */
  private void createRevisionDeployment(DeploymentPlan plan, String step) {
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .resource(
            new DeploymentBuilder()
                .withNewMetadata()
                .withName(step + "-00001-deployment")
                .withNamespace(NAMESPACE)
                .withLabels(Labels.forPlan(plan))
                .addToLabels("serving.knative.dev/revision", step + "-00001")
                .endMetadata()
                .build())
        .create();
  }

  private void drained(DeploymentPlan plan) {
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(plan.orchestrator().name())
        .editStatus(
            live ->
                new DeploymentBuilder(live).withNewStatus().withReplicas(0).endStatus().build());
  }

  private void relabel(ResourceDefinitionContext context, String name, String versionId) {
    client
        .genericKubernetesResources(context)
        .inNamespace(NAMESPACE)
        .withName(name)
        .edit(
            live -> {
              live.getMetadata().getLabels().put(Labels.VERSION, versionId);
              return live;
            });
  }

  private DeploymentPlan workflow(String name, String version, String... tasks) {
    StringBuilder text =
        new StringBuilder(
            """
            document:
              dsl: '1.0.0'
              namespace: default
              name: %s
              version: '%s.0.0'
            do:
            """
                .formatted(name, version));
    for (String task : tasks) {
      text.append(
          """
            - %s:
                call: http
                with:
                  method: get
                  endpoint: http://backend.local/
          """
              .formatted(task));
    }
    return compiler.compile(text.toString());
  }

  private GenericKubernetesResource service(String step) {
    return get(ResourceContexts.KNATIVE_SERVICE, step);
  }

  private GenericKubernetesResource policy(String step) {
    return get(ResourceContexts.WORKFLOW_ACCESS_POLICY, step + "-wap");
  }

  private GenericKubernetesResource get(ResourceDefinitionContext context, String name) {
    return client.genericKubernetesResources(context).inNamespace(NAMESPACE).withName(name).get();
  }

  private Deployment deployment(DeploymentPlan plan) {
    return client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(plan.orchestrator().name())
        .get();
  }

  private HasMetadata definition(DeploymentPlan plan) {
    return client.configMaps().inNamespace(NAMESPACE).withName(plan.definitionResource()).get();
  }

  private static String version(HasMetadata resource) {
    return resource.getMetadata().getLabels().get(Labels.VERSION);
  }

  private List<String> resourcesOf(String workflow) {
    return resources(Labels.workflow(workflow));
  }

  private List<String> resourcesOf(String workflow, String versionId) {
    return resources(Labels.version(workflow, versionId));
  }

  private List<String> resources(Map<String, String> labels) {
    Stream<? extends HasMetadata> dynamic =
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
    Stream<? extends HasMetadata> typed =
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
