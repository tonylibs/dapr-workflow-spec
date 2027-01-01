package io.dws.controller.k8s;

import static io.dws.controller.k8s.ExpressionFunctionFixtures.function;
import static io.dws.controller.k8s.ExpressionFunctionFixtures.site;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.dapr.client.DaprClient;
import io.dws.controller.compile.WorkflowCompiler;
import io.dws.controller.config.DwsConfig;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatusBuilder;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Mono;

/** The apply pass with expression functions against a fake cluster; a hook plays Knative. */
@QuarkusTest
@TestProfile(ExpressionFunctionDeployTest.AppToken.class)
@WithKubernetesTestServer
class ExpressionFunctionDeployTest {

  /** Secret-reading functions are only deployed with an app token. */
  public static class AppToken implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("dws.jq.app-token-secret", ExpressionFunctionFixtures.APP_TOKEN_SECRET);
    }
  }

  private static final String NAMESPACE = "default";

  private static final String STARTUP_ERROR =
      "Revision \"x-00001\" failed with message: Container failed with: invalid expression: .[ .";

  @Inject KubernetesClient client;
  @Inject WorkflowCompiler compiler;
  @Inject StackApplier applier;
  @Inject StackReader reader;
  @Inject DaprClient daprClient;
  @Inject DwsConfig config;

  private final ExpressionFunction plain =
      function(site("checkStock", "if", "checkstock-jq-if"), "check-inventory");
  private final ExpressionFunction secret =
      function(
          site(
              "chargePayment",
              "from",
              "chargepayment-jq-from",
              "$secrets.token",
              List.of(),
              Set.of("token")),
          "charge-payment");

  private FakeDeployClock clock;

  @BeforeEach
  void cleanCluster() {
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    applier.deleteWorkflow("order");
    clock = new FakeDeployClock();
    QuarkusMock.installMockForType(clock, DeployClock.class);
  }

  private DeploymentPlan order(String chargePath, ExpressionFunction... functions) {
    try {
      String yaml =
          new String(
              getClass().getResourceAsStream("/fixtures/order.yaml").readAllBytes(),
              StandardCharsets.UTF_8);
      return compiler
          .compile(yaml.replace("/api/charge", chargePath))
          .withExpressionFunctions(List.of(functions));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private List<GenericKubernetesResource> list(
      ResourceDefinitionContext context, Map<String, String> labels) {
    return client
        .genericKubernetesResources(context)
        .inNamespace(NAMESPACE)
        .withLabels(labels)
        .list()
        .getItems();
  }

  private List<String> names(ResourceDefinitionContext context, Map<String, String> labels) {
    return list(context, labels).stream().map(r -> r.getMetadata().getName()).toList();
  }

  private void knativeReports(String ready, String message) {
    knative(service -> report(service, ready, message));
  }

  /** Runs {@code play} on every function Service each time the deploy waits. */
  private void knative(Consumer<GenericKubernetesResource> play) {
    clock.onSleep(
        () ->
            list(ResourceContexts.KNATIVE_SERVICE, Map.of(Labels.STEP_TYPE, Labels.STEP_TYPE_JQ))
                .forEach(play));
  }

  /** The three conditions Knative reports, the cause on ConfigurationsReady only. */
  private void report(GenericKubernetesResource service, String ready, String cause) {
    if (service.getMetadata().getGeneration() == null) {
      service.getMetadata().setGeneration(1L);
    }
    String summary =
        "Configuration \""
            + service.getMetadata().getName()
            + "\" does not have any ready Revision.";
    service.setAdditionalProperty(
        "status",
        Map.of(
            "observedGeneration",
            service.getMetadata().getGeneration(),
            "conditions",
            List.of(
                Map.of("type", "ConfigurationsReady", "status", ready, "message", cause),
                Map.of("type", "Ready", "status", ready, "message", summary),
                Map.of("type", "RoutesReady", "status", ready, "message", summary))));
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .resource(service)
        .update();
  }

  private GenericKubernetesResource get(ResourceDefinitionContext context, String name) {
    return client.genericKubernetesResources(context).inNamespace(NAMESPACE).withName(name).get();
  }

  private GenericKubernetesResource service(String name) {
    return get(ResourceContexts.KNATIVE_SERVICE, name);
  }

  @Test
  @DisplayName("ready functions are deployed with their version and are not listed as steps")
  void deploysReadyFunctions() {
    knativeReports("True", "");
    DeploymentPlan plan = order("/api/charge", plain, secret);

    applier.apply(plan);

    assertThat(names(ResourceContexts.KNATIVE_SERVICE, Labels.workflow("order")))
        .contains("checkstock-jq-if", "chargepayment-jq-from");
    assertThat(names(ResourceContexts.DAPR_COMPONENT, Labels.workflow("order")))
        .contains(plan.definitionResource() + "-secrets");
    assertThat(reader.get("order").orElseThrow().steps())
        .containsExactlyInAnyOrder("check-inventory", "charge-payment", "notify-out-of-stock");
  }

  @Test
  @DisplayName(
      "a function that cannot start fails the deploy and leaves the previous version alone")
  void badExpressionFailsTheDeploy() {
    knativeReports("True", "");
    DeploymentPlan previous = order("/api/charge", plain);
    applier.apply(previous);
    reset(daprClient);
    when(daprClient.publishEvent(anyString(), anyString(), any())).thenReturn(Mono.empty());
    knativeReports("False", STARTUP_ERROR);
    DeploymentPlan next = order("/api/charge-v2", secret);

    ExpressionFunctionNotReadyException failure =
        catchThrowableOfType(ExpressionFunctionNotReadyException.class, () -> applier.apply(next));

    assertThat(failure)
        .hasMessage(
            "Expression functions failed to start: expression site 'chargePayment.jq.from' (owner"
                + " 'chargePayment', site 'from'): "
                + STARTUP_ERROR);
    assertThat(failedEventError()).isEqualTo(failure.getMessage());
    assertThat(
            client
                .apps()
                .deployments()
                .inNamespace(NAMESPACE)
                .withName(next.orchestrator().name())
                .get())
        .isNull();
    assertThat(
            client
                .apps()
                .deployments()
                .inNamespace(NAMESPACE)
                .withName(previous.orchestrator().name())
                .get()
                .getMetadata()
                .getAnnotations())
        .satisfiesAnyOf(
            annotations -> assertThat(annotations).isNullOrEmpty(),
            annotations -> assertThat(annotations).doesNotContainKey(Labels.DRAIN));
    assertThat(names(ResourceContexts.KNATIVE_SERVICE, Labels.version("order", next.versionId())))
        .isEmpty();
  }

  @Test
  @DisplayName("a secret reader Knative keeps waiting on times out naming the grant it needs")
  void missingSecretGrantNamesTheSecretsAndAccount() {
    String waiting =
        "Configuration \"chargepayment-jq-from\" is waiting for a Revision to become ready.";
    knativeReports("Unknown", waiting);

    assertThatThrownBy(() -> applier.apply(order("/api/charge", secret)))
        .isInstanceOf(ExpressionFunctionNotReadyException.class)
        .hasMessage(
            "Expression functions were not ready within 90s: expression site"
                + " 'chargePayment.jq.from' (owner 'chargePayment', site 'from'): "
                + waiting
                + " (reads Secrets 'token'; they must exist and be readable by ServiceAccount"
                + " 'dws-jq'); every function also needs key 'token' of Secret"
                + " 'dws-jq-app-api-token'");

    assertThat(functionState()).isEmpty();
  }

  @SuppressWarnings("unchecked")
  private Object failedEventError() {
    ArgumentCaptor<Object> bodies = ArgumentCaptor.forClass(Object.class);
    verify(daprClient, atLeastOnce())
        .publishEvent(eq("pubsub"), eq("dws.events"), bodies.capture());
    return bodies.getAllValues().stream()
        .map(body -> (Map<String, Object>) body)
        .filter(body -> "io.dws.deployment.failed".equals(body.get("type")))
        .map(body -> ((Map<String, Object>) body.get("data")).get("error"))
        .findFirst()
        .orElseThrow();
  }

  @Test
  @DisplayName("deleting the workflow removes every function resource")
  void deletionRemovesFunctionResources() {
    knativeReports("True", "");
    applier.apply(order("/api/charge", plain, secret));

    applier.deleteWorkflow("order");

    assertThat(list(ResourceContexts.KNATIVE_SERVICE, Labels.workflow("order"))).isEmpty();
    assertThat(list(ResourceContexts.DAPR_CONFIGURATION, Labels.workflow("order"))).isEmpty();
    assertThat(list(ResourceContexts.DAPR_COMPONENT, Labels.workflow("order"))).isEmpty();
  }

  @Test
  @DisplayName("collecting a drained version removes its functions, Configurations and store")
  void collectionRemovesFunctionResources() {
    knativeReports("True", "");
    DeploymentPlan previous = order("/api/charge", plain, secret);
    applier.apply(previous);
    applier.apply(order("/api/charge-v2"));
    client
        .apps()
        .deployments()
        .inNamespace(NAMESPACE)
        .withName(previous.orchestrator().name())
        .editStatus(
            deployment -> {
              deployment.setStatus(new DeploymentStatusBuilder().withReplicas(0).build());
              return deployment;
            });

    applier.reconcile();

    Map<String, String> collected = Labels.version("order", previous.versionId());
    assertThat(list(ResourceContexts.KNATIVE_SERVICE, collected)).isEmpty();
    assertThat(list(ResourceContexts.DAPR_CONFIGURATION, collected)).isEmpty();
    assertThat(list(ResourceContexts.DAPR_COMPONENT, collected)).isEmpty();
  }

  private static ExpressionFunction changed(String expression) {
    return function(
        site("checkStock", "if", "checkstock-jq-if", expression, List.of(), Set.of()),
        "check-inventory");
  }

  /** Spec and labels of every function resource, keyed by kind and name. */
  private Map<String, Object> functionState() {
    Map<String, Object> state = new TreeMap<>();
    for (ResourceDefinitionContext context :
        List.of(
            ResourceContexts.KNATIVE_SERVICE,
            ResourceContexts.DAPR_CONFIGURATION,
            ResourceContexts.DAPR_COMPONENT)) {
      for (GenericKubernetesResource resource : list(context, Labels.workflow("order"))) {
        String name = resource.getMetadata().getName();
        if (name.contains("-jq-") || name.endsWith("-secrets")) {
          state.put(
              context.getKind() + "/" + name,
              List.of(
                  resource.getMetadata().getLabels(),
                  String.valueOf(resource.getAdditionalProperties().get("spec"))));
        }
      }
    }
    return state;
  }

  private void assertNotDrained(DeploymentPlan plan) {
    var annotations =
        client
            .apps()
            .deployments()
            .inNamespace(NAMESPACE)
            .withName(plan.orchestrator().name())
            .get()
            .getMetadata()
            .getAnnotations();
    assertThat(annotations == null ? Map.of() : annotations).doesNotContainKey(Labels.DRAIN);
  }

  @Test
  @DisplayName("a bad new expression on a live site restores the old Service")
  void restoresTheSameSiteOfTheActiveVersion() {
    knativeReports("True", "");
    DeploymentPlan previous = order("/api/charge", changed(".x"));
    applier.apply(previous);
    Map<String, Object> before = functionState();
    knativeReports("False", STARTUP_ERROR);

    assertThatThrownBy(() -> applier.apply(order("/api/charge-v2", changed(".["))))
        .isInstanceOf(ExpressionFunctionNotReadyException.class)
        .hasMessageEndingWith(STARTUP_ERROR);

    assertThat(functionState()).isEqualTo(before);
    assertThat(service("checkstock-jq-if").getAdditionalProperties().get("status")).isNull();
    assertNotDrained(previous);
  }

  /** The mock server has no webhook, so the test stamps what Knative would. */
  private void stampKnativeUserInfo(String name) {
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName(name)
        .edit(
            live -> {
              live.getMetadata()
                  .setAnnotations(
                      Map.of(
                          "serving.knative.dev/creator", "creator",
                          "serving.knative.dev/lastModifier", "modifier"));
              return live;
            });
  }

  @Test
  @DisplayName("a new version and a restore both keep the annotations Knative stamped")
  void updatesKeepKnativeUserInfoAnnotations() {
    Map<String, String> stamped =
        Map.of(
            "serving.knative.dev/creator", "creator",
            "serving.knative.dev/lastModifier", "modifier");
    knativeReports("True", "");
    applier.apply(order("/api/charge", changed(".x")));
    stampKnativeUserInfo("checkstock-jq-if");

    applier.apply(order("/api/charge-v2", changed(".y")));

    assertThat(service("checkstock-jq-if").getMetadata().getAnnotations())
        .containsAllEntriesOf(stamped);

    knativeReports("False", STARTUP_ERROR);
    assertThatThrownBy(() -> applier.apply(order("/api/charge-v3", changed(".["))))
        .isInstanceOf(ExpressionFunctionNotReadyException.class);

    assertThat(service("checkstock-jq-if").getMetadata().getAnnotations())
        .containsAllEntriesOf(stamped);
  }

  @Test
  @DisplayName("a bad site also restores the good sites deployed with it")
  void restoresTheGoodSiteToo() {
    ExpressionFunction other = function(site("decide", "if", "decide-jq-if"), "order");
    knativeReports("True", "");
    applier.apply(order("/api/charge", changed(".x"), other));
    Map<String, Object> before = functionState();
    knative(
        service -> {
          boolean bad = "checkstock-jq-if".equals(service.getMetadata().getName());
          report(service, bad ? "False" : "True", bad ? STARTUP_ERROR : "");
        });

    assertThatThrownBy(() -> applier.apply(order("/api/charge-v2", changed(".["), other)))
        .isInstanceOf(ExpressionFunctionNotReadyException.class);

    assertThat(functionState()).isEqualTo(before);
  }

  @Test
  @DisplayName("a new site that fails leaves no resource of its own and nothing else changed")
  void removesTheResourcesOfAFailedNewSite() {
    knativeReports("True", "");
    applier.apply(order("/api/charge", changed(".x")));
    Map<String, Object> before = functionState();
    knative(
        service -> {
          boolean bad = "chargepayment-jq-from".equals(service.getMetadata().getName());
          report(service, bad ? "False" : "True", bad ? STARTUP_ERROR : "");
        });

    assertThatThrownBy(() -> applier.apply(order("/api/charge-v2", changed(".x"), secret)))
        .isInstanceOf(ExpressionFunctionNotReadyException.class);

    assertThat(functionState()).isEqualTo(before);
  }

  @Test
  @DisplayName("re-posting the active version and failing restores, never deletes")
  void failedRepostOfTheActiveVersionKeepsItsResources() {
    knativeReports("True", "");
    DeploymentPlan active = order("/api/charge", changed(".x"), secret);
    applier.apply(active);
    Map<String, Object> before = functionState();
    clock.onSleep(() -> {});
    knativeReports("False", STARTUP_ERROR);
    list(ResourceContexts.KNATIVE_SERVICE, Map.of(Labels.STEP_TYPE, Labels.STEP_TYPE_JQ))
        .forEach(service -> report(service, "False", STARTUP_ERROR));

    assertThatThrownBy(() -> applier.apply(active))
        .isInstanceOf(ExpressionFunctionNotReadyException.class);

    assertThat(functionState()).isEqualTo(before);
  }

  @Test
  @DisplayName("a deploy superseded while waiting fails and leaves the newer Service alone")
  void leavesTheNewerVersionAlone() {
    knative(
        service -> {
          service.getMetadata().getLabels().put(Labels.VERSION, "vnewer");
          report(service, "True", "");
        });
    DeploymentPlan plan = order("/api/charge", changed(".x"));

    assertThatThrownBy(() -> applier.apply(plan))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessageContaining("superseded")
        .hasMessageContaining("vnewer");

    assertThat(service("checkstock-jq-if").getMetadata().getLabels())
        .containsEntry(Labels.VERSION, "vnewer");
    assertThat(list(ResourceContexts.DAPR_CONFIGURATION, Labels.version("order", plan.versionId())))
        .extracting(r -> r.getMetadata().getName())
        .noneMatch(name -> name.startsWith("checkstock-jq-if"));
  }

  private void existingService(String name, Map<String, String> labels) {
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .resource(
            new GenericKubernetesResourceBuilder()
                .withApiVersion("serving.knative.dev/v1")
                .withKind("Service")
                .withNewMetadata()
                .withName(name)
                .withNamespace(NAMESPACE)
                .withLabels(labels)
                .endMetadata()
                .build())
        .create();
  }

  @Test
  @DisplayName("another workflow's Service with a function's name stops the deploy untouched")
  void refusesAForeignWorkflowsService() {
    existingService("chargepayment-jq-from", Labels.of("billing", "v1"));
    DeploymentPlan plan = order("/api/charge", changed(".x"), secret);

    assertThatThrownBy(() -> applier.apply(plan))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessage(
            "Expression functions cannot be deployed: expression site 'chargePayment.jq.from'"
                + " (owner 'chargePayment', site 'from'): Service 'chargepayment-jq-from' belongs"
                + " to workflow 'billing'");

    assertThat(functionState()).isEmpty();
    assertThat(service("chargepayment-jq-from").getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "billing");
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName("chargepayment-jq-from")
        .delete();
  }

  @Test
  @DisplayName("a Service the controller does not manage is not taken over")
  void refusesAnUnmanagedService() {
    existingService("checkstock-jq-if", Map.of("app", "someone-else"));

    assertThatThrownBy(() -> applier.apply(order("/api/charge", changed(".x"))))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessageContaining("Service 'checkstock-jq-if' is not managed by dws-controller");

    assertThat(service("checkstock-jq-if").getMetadata().getLabels()).containsOnlyKeys("app");
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName("checkstock-jq-if")
        .delete();
  }

  private void delete(String service) {
    client
        .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
        .inNamespace(NAMESPACE)
        .withName(service)
        .delete();
  }

  private static Map<String, String> functionLabels(String workflow) {
    Map<String, String> labels = new TreeMap<>(Labels.of(workflow, "v1"));
    labels.put(Labels.STEP_TYPE, Labels.STEP_TYPE_JQ);
    return labels;
  }

  /** Every object of the version, whatever its kind. */
  private List<String> resourcesOf(DeploymentPlan plan) {
    Map<String, String> version = Labels.version(plan.workflow(), plan.versionId());
    List<String> found = new ArrayList<>();
    for (ResourceDefinitionContext context :
        List.of(
            ResourceContexts.KNATIVE_SERVICE,
            ResourceContexts.DAPR_CONFIGURATION,
            ResourceContexts.DAPR_COMPONENT,
            ResourceContexts.DAPR_HTTP_ENDPOINT,
            ResourceContexts.WORKFLOW_ACCESS_POLICY)) {
      names(context, version).forEach(name -> found.add(context.getKind() + "/" + name));
    }
    client.configMaps().inNamespace(NAMESPACE).withLabels(version).list().getItems().stream()
        .map(configMap -> "ConfigMap/" + configMap.getMetadata().getName())
        .forEach(found::add);
    return found;
  }

  @Test
  @DisplayName("a version whose function cannot start leaves nothing in the cluster")
  void aRejectedVersionLeavesNothing() {
    knativeReports("False", STARTUP_ERROR);
    DeploymentPlan plan = order("/api/charge", secret);

    assertThatThrownBy(() -> applier.apply(plan))
        .isInstanceOf(ExpressionFunctionNotReadyException.class);

    assertThat(resourcesOf(plan)).isEmpty();
  }

  @Test
  @DisplayName("a step of the same workflow is not turned into a function")
  void refusesAStepOfTheSameWorkflow() {
    Map<String, String> step = new TreeMap<>(Labels.of("order", "v1"));
    step.put(Labels.STEP_TYPE, "call-http");
    existingService("checkstock-jq-if", step);
    DeploymentPlan plan = order("/api/charge", changed(".x"));

    assertThatThrownBy(() -> applier.apply(plan))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessageEndingWith("Service 'checkstock-jq-if' is a step of workflow 'order'");

    assertThat(service("checkstock-jq-if").getMetadata().getLabels())
        .containsEntry(Labels.STEP_TYPE, "call-http");
    assertThat(resourcesOf(plan)).isEmpty();
  }

  @Test
  @DisplayName("a step does not replace another workflow's function, with or without functions")
  void refusesAStepOverAFunction() {
    knativeReports("True", "");
    existingService("check-inventory", functionLabels("billing"));
    for (DeploymentPlan plan :
        List.of(order("/api/charge"), order("/api/charge-v2", changed(".x")))) {

      assertThatThrownBy(() -> applier.apply(plan))
          .isInstanceOf(ServiceConflictException.class)
          .hasMessage(
              "Step services cannot be deployed: Service 'check-inventory' is an expression"
                  + " function of workflow 'billing'");

      assertThat(service("check-inventory").getMetadata().getLabels())
          .containsEntry(Labels.WORKFLOW, "billing");
      assertThat(resourcesOf(plan)).isEmpty();
    }
    delete("check-inventory");
  }

  @Test
  @DisplayName("a function deployed while this deploy waits is not replaced by a step")
  void refusesAStepOverAFunctionThatAppearsLater() {
    knative(
        service -> {
          report(service, "True", "");
          if (service("check-inventory") == null) {
            existingService("check-inventory", functionLabels("billing"));
          }
        });

    assertThatThrownBy(() -> applier.apply(order("/api/charge", changed(".x"))))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessageContaining("'check-inventory' is an expression function of workflow 'billing'");

    assertThat(service("check-inventory").getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "billing");
    delete("check-inventory");
  }

  @Test
  @DisplayName("a step another workflow deploys while this deploy waits is not replaced")
  void refusesAStepThatAppearsLater() {
    knative(
        service -> {
          report(service, "True", "");
          if (service("check-inventory") == null) {
            existingService("check-inventory", Labels.of("billing", "v1"));
          }
        });

    assertThatThrownBy(() -> applier.apply(order("/api/charge", changed(".x"))))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessageEndingWith("Service 'check-inventory' belongs to workflow 'billing'");

    assertThat(service("check-inventory").getMetadata().getLabels())
        .isEqualTo(Labels.of("billing", "v1"));
    delete("check-inventory");
  }

  @Test
  @DisplayName("two workflows that both found the name free: the second write fails")
  void overlappingDeploysOfTwoWorkflows() {
    // Runs after the deployer's check and right before its Service writes.
    ExpressionFunctionSynthesizer overtaken =
        new ExpressionFunctionSynthesizer(config) {
          @Override
          public List<GenericKubernetesResource> services(DeploymentPlan plan, String namespace) {
            existingService("checkstock-jq-if", functionLabels("billing"));
            return super.services(plan, namespace);
          }
        };
    DeploymentPlan plan = order("/api/charge", changed(".x"));

    assertThatThrownBy(
            () -> new ExpressionFunctionDeployer(client, overtaken, clock, config).deploy(plan))
        .isInstanceOf(ServiceConflictException.class)
        .hasMessageEndingWith("Service 'checkstock-jq-if' belongs to workflow 'billing'");

    assertThat(service("checkstock-jq-if").getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "billing");
    assertThat(resourcesOf(plan)).isEmpty();
    delete("checkstock-jq-if");
  }
}
