package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
import io.dws.controller.compile.Names;
import io.dws.controller.compile.WorkflowCompiler;
import io.dws.controller.model.DeploymentPlan;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.kubernetes.client.WithKubernetesTestServer;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** {@code dws.jq.v1-enabled}: the functions the compiler plans are the ones that are deployed. */
@QuarkusTest
@WithKubernetesTestServer
@TestProfile(V1ExpressionFunctionDeployTest.Enabled.class)
class V1ExpressionFunctionDeployTest {

  public static class Enabled implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("dws.jq.v1-enabled", "true");
    }
  }

  private static final String NAMESPACE = "default";

  /** The fake clock starts behind the cluster's real timestamps. */
  private static final Duration LATER_THAN_ANY_TIMESTAMP = Duration.ofDays(36_500);

  @Inject KubernetesClient client;
  @Inject WorkflowCompiler compiler;
  @Inject StackApplier applier;
  @Inject DaprClient daprClient;

  private FakeDeployClock clock;

  @BeforeEach
  void setUp() {
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    applier.deleteWorkflow("order");
    clock = new FakeDeployClock();
    clock.onSleep(() -> functionServices().forEach(this::reportReady));
    QuarkusMock.installMockForType(clock, DeployClock.class);
  }

  private List<GenericKubernetesResource> functionServices() {
    return client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withLabels(Map.of(Labels.STEP_TYPE, Labels.STEP_TYPE_JQ))
        .list()
        .getItems();
  }

  private void reportReady(GenericKubernetesResource service) {
    if (service.getMetadata().getGeneration() == null) {
      service.getMetadata().setGeneration(1L);
    }
    service.setAdditionalProperty(
        "status",
        Map.of(
            "observedGeneration",
            service.getMetadata().getGeneration(),
            "conditions",
            List.of(Map.of("type", "Ready", "status", "True"))));
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .resource(service)
        .update();
  }

  private GenericKubernetesResource get(ResourceDefinitionContext context, String name) {
    return client.genericKubernetesResources(context).inNamespace(NAMESPACE).withName(name).get();
  }

  private static String order() throws IOException {
    try (var fixture =
        V1ExpressionFunctionDeployTest.class.getResourceAsStream("/fixtures/order.yaml")) {
      return new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  @DisplayName("a compiled workflow's expression becomes a function only its orchestrator may call")
  void deploysWhatTheCompilerPlanned() throws IOException {
    DeploymentPlan plan = compiler.compile(order());

    applier.apply(plan);

    assertThat(plan.expressionFunctions()).hasSize(1);
    var site = plan.expressionFunctions().getFirst().site();
    assertThat(functionServices())
        .singleElement()
        .satisfies(
            service -> {
              assertThat(service.getMetadata().getName()).isEqualTo(site.appId());
              assertThat(ExpressionFunctionFixtures.env(service))
                  .containsEntry("JQ_EXPRESSION", ".inStock")
                  .containsEntry("JQ_SITE", site.id());
            });
    GenericKubernetesResource configuration =
        get(
            ResourceContexts.DAPR_CONFIGURATION,
            Names.daprConfiguration(site.appId(), plan.versionId()));
    assertThat(configuration.<String>get("spec", "accessControl", "policies", 0, "appId"))
        .isEqualTo(plan.orchestrator().appId());
    assertThat(
            client
                .apps()
                .deployments()
                .inNamespace(NAMESPACE)
                .withName(plan.orchestrator().name())
                .get())
        .isNotNull();
  }

  @Test
  @DisplayName("the functions of a version that was never deployed are collected with it")
  void collectsTheFunctionsOfAnUndeployedVersion() throws IOException {
    DeploymentPlan plan = compiler.compile(order());
    applier.apply(plan);
    String function = plan.expressionFunctions().getFirst().site().appId();
    String configuration = Names.daprConfiguration(function, plan.versionId());
    deleteOrchestrator(plan);

    clock.advance(LATER_THAN_ANY_TIMESTAMP);
    applier.reconcile();

    assertThat(get(ResourceContexts.KNATIVE_SERVICE, function)).isNull();
    assertThat(get(ResourceContexts.DAPR_CONFIGURATION, configuration)).isNull();
  }

  @Test
  @DisplayName("a function that an undeployed version relabelled is kept for the version using it")
  void keepsAFunctionInUse() throws IOException {
    applier.apply(compiler.compile(order()));
    DeploymentPlan undeployed =
        compiler.compile(order().replace("  version: '1.0.0'", "  version: '1.0.1'"));
    applier.apply(undeployed);
    String function = undeployed.expressionFunctions().getFirst().site().appId();
    deleteOrchestrator(undeployed);

    clock.advance(LATER_THAN_ANY_TIMESTAMP);
    applier.reconcile();

    assertThat(get(ResourceContexts.KNATIVE_SERVICE, function).getMetadata().getLabels())
        .containsEntry(Labels.VERSION, undeployed.versionId());
  }

  private void deleteOrchestrator(DeploymentPlan plan) {
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(plan.orchestrator().name())
        .delete();
  }
}
