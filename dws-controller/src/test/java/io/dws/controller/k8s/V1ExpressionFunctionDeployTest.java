package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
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

  @Inject KubernetesClient client;
  @Inject WorkflowCompiler compiler;
  @Inject StackApplier applier;
  @Inject DaprClient daprClient;

  @BeforeEach
  void setUp() {
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    applier.deleteWorkflow("order");
    FakeDeployClock clock = new FakeDeployClock();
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
    service.getMetadata().setGeneration(1L);
    service.setAdditionalProperty(
        "status",
        Map.of(
            "observedGeneration",
            1L,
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
            io.dws.controller.compile.Names.daprConfiguration(site.appId(), plan.versionId()));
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
}
