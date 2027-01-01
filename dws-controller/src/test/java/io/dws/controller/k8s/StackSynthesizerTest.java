package io.dws.controller.k8s;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.dws.controller.compile.Names;
import io.dws.controller.compile.V1OrchestratorCompiler;
import io.dws.controller.compile.WorkflowCompiler;
import io.dws.controller.config.ImagePullSecretPolicy;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.EnvValue.Literal;
import io.dws.controller.model.EnvValue.SecretKeyRef;
import io.dws.controller.model.ImageCatalog;
import io.dws.controller.model.OAuthEndpoint;
import io.dws.controller.model.OrchestratorSpec;
import io.dws.controller.model.StepService;
import io.dws.controller.model.TaskKind;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.EnvVarBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Direct unit tests for the pure cdk8s synthesis in {@link StackSynthesizer} — no cluster involved.
 * Focuses on the per-step Knative Service annotations, in particular the task-kind-conditional
 * {@code autoscaling.knative.dev/min-scale}.
 */
class StackSynthesizerTest {

  private static final String NAMESPACE = "default";
  private static final String SERVICE_ACCOUNT = "dws-orchestrator";
  private static final String STEP_SERVICE_ACCOUNT = "dws-task";
  private static final String OVERRIDE_SERVICE_ACCOUNT = "dws-task-override";
  private static final ImageCatalog IMAGES =
      new ImageCatalog(
          "sw-call-http:1.0",
          "sw-call-openapi:1.0",
          "sw-call-grpc:1.0",
          "sw-call-asyncapi:1.0",
          "sw-call-a2a:1.0",
          "sw-run-shell:1.0",
          "sw-run-script-js:1.0",
          "sw-run-script-python:1.0",
          "sw-orchestrator:1.0");

  private final StackSynthesizer synthesizer = new StackSynthesizer();
  private final WorkflowCompiler compiler =
      new V1OrchestratorCompiler(IMAGES, ignored -> "openapi".getBytes(StandardCharsets.UTF_8));

  @ParameterizedTest
  @EnumSource(
      value = TaskKind.class,
      names = {"CALL_HTTP", "RUN_SHELL", "RUN_SCRIPT_JS", "RUN_SCRIPT_PYTHON"})
  @DisplayName("an activity-invoked step stays live with min-scale 1")
  void activityStepStaysLive(TaskKind kind) {
    Map<String, String> annotations = synthesizeStepAnnotations(kind);

    assertThat(annotations).containsEntry("autoscaling.knative.dev/min-scale", "1");
  }

  @Test
  @DisplayName("a call:openapi step keeps scale-to-zero with min-scale 0")
  void openApiStepScalesToZero() {
    Map<String, String> annotations = synthesizeStepAnnotations(TaskKind.CALL_OPENAPI);

    assertThat(annotations).containsEntry("autoscaling.knative.dev/min-scale", "0");
  }

  @ParameterizedTest
  @EnumSource(TaskKind.class)
  @DisplayName("the dapr annotations are unchanged regardless of task kind")
  void daprAnnotationsUnchanged(TaskKind kind) {
    Map<String, String> annotations = synthesizeStepAnnotations(kind);

    assertThat(annotations)
        .containsEntry("dapr.io/enabled", "true")
        .containsEntry("dapr.io/app-id", "sync-inventory")
        .containsEntry("dapr.io/app-port", "8080");
  }

  @ParameterizedTest
  @EnumSource(TaskKind.class)
  @DisplayName("every Knative step moves daprd metrics off queue-proxy's 9090")
  void knativeStepMovesDaprMetricsPort(TaskKind kind) {
    Map<String, String> annotations = synthesizeStepAnnotations(kind);

    assertThat(annotations).containsEntry("dapr.io/metrics-port", "9095");
  }

  @Test
  @DisplayName("the step daprd metrics port clashes with no other listener in the pod")
  void daprMetricsPortIsFreeInAKnativePod() {
    // Knative Serving's queue-proxy (pkg/networking/constants.go, k8s_validation.go
    // reservedPorts): 8012 http, 8013 h2c, 8112 https, 8022 admin, 9090 autoscaler metrics,
    // 9091 request metrics, 8008 profiling. daprd's own injector defaults: 3500 http,
    // 3501 public/healthz, 40000 debug, 50001 api gRPC, 50002 internal gRPC. 8080 is the step
    // container's app port.
    List<Integer> taken =
        List.of(8012, 8013, 8112, 8022, 9090, 9091, 8008, 3500, 3501, 40000, 50001, 50002, 8080);

    assertThat(Integer.parseInt(StackSynthesizer.STEP_DAPR_METRICS_PORT)).isNotIn(taken);
  }

  @ParameterizedTest
  @EnumSource(
      value = TaskKind.class,
      names = {"CALL_HTTP", "RUN_SHELL", "RUN_SCRIPT_JS", "RUN_SCRIPT_PYTHON"})
  @DisplayName("an activity-invoked step gets a WorkflowAccessPolicy allowing the orchestrator")
  void activityStepGetsAccessPolicy(TaskKind kind) {
    StepService step =
        new StepService("sync-inventory", kind, "ghcr.io/tonylibs/step:latest", Map.of());

    List<GenericKubernetesResource> policies =
        synthesizer.workflowAccessPolicies(planWith(step), NAMESPACE);

    assertThat(policies).hasSize(1);
    GenericKubernetesResource policy = policies.get(0);
    assertThat(policy.getKind()).isEqualTo("WorkflowAccessPolicy");
    assertThat(scopesOf(policy)).containsExactly("sync-inventory");

    Map<String, Object> rule = firstRuleOf(policy);
    assertThat(callerAppIds(rule)).containsExactly("order");
    assertThat(activityNames(rule)).containsExactly("Run");
  }

  @Test
  @DisplayName("a call:openapi step gets no WorkflowAccessPolicy")
  void openApiStepGetsNoAccessPolicy() {
    StepService step =
        new StepService(
            "lookup-price", TaskKind.CALL_OPENAPI, "ghcr.io/tonylibs/step:latest", Map.of());

    assertThat(synthesizer.workflowAccessPolicies(planWith(step), NAMESPACE)).isEmpty();
  }

  @Test
  @DisplayName("a Knative step renders literals and Kubernetes secret-key environment sources")
  void knativeStepRendersTypedEnvironmentValues() {
    Map<String, io.dws.controller.model.EnvValue> env = new LinkedHashMap<>();
    env.put("AUTH_SCHEME", new Literal("bearer"));
    env.put("AUTH_TOKEN", new SecretKeyRef("apitoken", "value"));
    StepService step =
        new StepService("call-api", TaskKind.CALL_HTTP, "ghcr.io/tonylibs/step:latest", env);

    List<Map<String, Object>> rendered =
        containerEnv(
            synthesizer
                .knativeServices(planWith(step), NAMESPACE, STEP_SERVICE_ACCOUNT)
                .getFirst());

    assertThat(rendered)
        .containsExactlyInAnyOrder(
            Map.of("name", "AUTH_SCHEME", "value", "bearer"),
            Map.of(
                "name",
                "AUTH_TOKEN",
                "valueFrom",
                Map.of("secretKeyRef", Map.of("name", "apitoken", "key", "value"))));
  }

  @Test
  @DisplayName("the orchestrator renders literals and Kubernetes secret-key environment sources")
  void orchestratorRendersTypedEnvironmentValues() {
    Map<String, io.dws.controller.model.EnvValue> env = new LinkedHashMap<>();
    env.put("DEFINITION_KEY", new Literal("definition"));
    env.put("SECRET_apitoken", new SecretKeyRef("apitoken", "value"));
    OrchestratorSpec orchestrator =
        new OrchestratorSpec(
            "order-orchestrator",
            "ghcr.io/tonylibs/dws-orchestrator:latest",
            "order",
            8080,
            1,
            env);
    DeploymentPlan plan =
        new DeploymentPlan(
            "order",
            "vabc12345",
            "order@vabc12345",
            "dws-def-order-vabc12345",
            "spec: text",
            List.of(),
            List.of(),
            orchestrator);

    List<EnvVar> rendered =
        synthesizer
            .orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT)
            .getSpec()
            .getTemplate()
            .getSpec()
            .getContainers()
            .getFirst()
            .getEnv();

    EnvVar literal = envVar(rendered, "DEFINITION_KEY");
    EnvVar secret = envVar(rendered, "SECRET_apitoken");
    assertThat(literal.getValue()).isEqualTo("definition");
    assertThat(literal.getValueFrom()).isNull();
    assertThat(secret.getValue()).isNull();
    assertThat(secret.getValueFrom().getSecretKeyRef().getName()).isEqualTo("apitoken");
    assertThat(secret.getValueFrom().getSecretKeyRef().getKey()).isEqualTo("value");
  }

  @Test
  @DisplayName("the orchestrator pod runs as the configured dedicated service account")
  void orchestratorRunsAsDedicatedServiceAccount() {
    DeploymentPlan plan = compiler.compile(noSecretDefinition());

    var podSpec =
        synthesizer
            .orchestratorDeployment(plan, NAMESPACE, "custom-orchestrator")
            .getSpec()
            .getTemplate()
            .getSpec();

    assertThat(podSpec.getServiceAccountName()).isEqualTo("custom-orchestrator");
  }

  @Test
  @DisplayName(
      "the definition store is handed over as DAPR_CONFIG_STORE, the name the orchestrator reads")
  void definitionStoreUsesTheOrchestratorsEnvVarName() {
    DeploymentPlan plan = compiler.compile(noSecretDefinition());

    List<EnvVar> rendered =
        synthesizer
            .orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT)
            .getSpec()
            .getTemplate()
            .getSpec()
            .getContainers()
            .getFirst()
            .getEnv();

    assertThat(envVar(rendered, "DAPR_CONFIG_STORE").getValue())
        .isEqualTo(plan.definitionResource());
    assertThat(rendered).extracting(EnvVar::getName).doesNotContain("DEFINITION_STORE");
  }

  @Test
  @DisplayName("declared workflow secrets are projected to the orchestrator with SECRET_ names")
  void declaredSecretsAreProjectedToOrchestrator() {
    DeploymentPlan plan = compiler.compile(sharedOAuthDefinition());

    List<EnvVar> rendered =
        synthesizer
            .orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT)
            .getSpec()
            .getTemplate()
            .getSpec()
            .getContainers()
            .getFirst()
            .getEnv();

    assertThat(rendered)
        .extracting(EnvVar::getName)
        .contains("SECRET_oauthclientid", "SECRET_oauthclientsecret");
    assertThat(envVar(rendered, "SECRET_oauthclientid").getValueFrom().getSecretKeyRef().getName())
        .isEqualTo("oauthclientid");
    assertThat(
            envVar(rendered, "SECRET_oauthclientsecret").getValueFrom().getSecretKeyRef().getKey())
        .isEqualTo("value");
  }

  @Test
  @DisplayName("a workflow without declared secrets keeps the literal orchestrator environment")
  void noSecretWorkflowKeepsLiteralOrchestratorEnvironment() {
    DeploymentPlan plan = compiler.compile(noSecretDefinition());

    List<EnvVar> rendered =
        synthesizer
            .orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT)
            .getSpec()
            .getTemplate()
            .getSpec()
            .getContainers()
            .getFirst()
            .getEnv();

    assertThat(rendered)
        .extracting(EnvVar::getName)
        .containsExactlyInAnyOrder("DAPR_CONFIG_STORE", "DEFINITION_KEY");
    assertThat(rendered).allSatisfy(value -> assertThat(value.getValueFrom()).isNull());
  }

  @Test
  @DisplayName(
      "equivalent OAuth calls share one endpoint and middleware; each step owns one configuration")
  void equivalentOAuthCallsShareScopedResources() {
    DeploymentPlan plan = compiler.compile(sharedOAuthDefinition());
    OAuthEndpoint descriptor = plan.oauthEndpoints().getFirst();

    List<GenericKubernetesResource> endpoints = synthesizer.oauthHttpEndpoints(plan, NAMESPACE);
    List<GenericKubernetesResource> middleware =
        synthesizer.oauthMiddlewareComponents(plan, NAMESPACE);
    List<GenericKubernetesResource> configurations =
        synthesizer.daprConfigurations(plan, NAMESPACE, ObservabilitySettings.OFF);

    assertThat(endpoints).hasSize(1);
    assertThat(middleware).hasSize(1);
    assertThat(configurations)
        .extracting(configuration -> configuration.getMetadata().getName())
        .containsExactly(
            Names.daprConfiguration("get-account", plan.versionId()),
            Names.daprConfiguration("list-accounts", plan.versionId()));
    assertThat(endpoints.getFirst().getMetadata().getName()).isEqualTo(descriptor.name());
    assertThat(endpoints.getFirst().getAdditionalProperties())
        .containsEntry("scopes", List.of("get-account", "list-accounts"));
    assertThat(spec(endpoints.getFirst())).containsEntry("baseUrl", "https://api.example.test");
    assertThat(middleware.getFirst().getAdditionalProperties())
        .containsEntry("scopes", List.of("get-account", "list-accounts"));
    assertThat(endpoints.getFirst().getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "oauth-resource-sharing")
        .containsEntry(Labels.VERSION, plan.versionId());
    assertThat(middleware.getFirst().getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "oauth-resource-sharing")
        .containsEntry(Labels.VERSION, plan.versionId());
    assertThat(configurations)
        .allSatisfy(
            configuration -> {
              assertThat(configuration.getMetadata().getLabels())
                  .containsEntry(Labels.WORKFLOW, "oauth-resource-sharing")
                  .containsEntry(Labels.VERSION, plan.versionId());
              assertThat(spec(configuration)).containsOnlyKeys("httpPipeline");
              assertThat(httpHandlers(configuration))
                  .containsExactly(
                      Map.of(
                          "name",
                          descriptor.name(),
                          "type",
                          "middleware.http.oauth2clientcredentials"));
            });

    assertThat(synthesizer.knativeServices(plan, NAMESPACE, STEP_SERVICE_ACCOUNT))
        .allSatisfy(
            service ->
                assertThat(templateAnnotations(service))
                    .containsEntry(
                        "dapr.io/config",
                        Names.daprConfiguration(
                            templateAnnotations(service).get("dapr.io/app-id"), plan.versionId())));
  }

  @Test
  @DisplayName(
      "a2a 'with.server' oauth2 synthesizes the same scoped resources and app-id match as http")
  void a2aServerOauth2SharesScopedResources() {
    DeploymentPlan plan = compiler.compile(a2aServerOAuthDefinition());
    OAuthEndpoint descriptor = plan.oauthEndpoints().getFirst();

    List<GenericKubernetesResource> endpoints = synthesizer.oauthHttpEndpoints(plan, NAMESPACE);
    List<GenericKubernetesResource> middleware =
        synthesizer.oauthMiddlewareComponents(plan, NAMESPACE);
    List<GenericKubernetesResource> configurations =
        synthesizer.daprConfigurations(plan, NAMESPACE, ObservabilitySettings.OFF);

    assertThat(endpoints).hasSize(1);
    assertThat(middleware).hasSize(1);
    assertThat(configurations).hasSize(1);
    assertThat(descriptor.appIds()).containsExactly("dispatch-agent");
    assertThat(endpoints.getFirst().getAdditionalProperties())
        .containsEntry("scopes", List.of("dispatch-agent"));
    assertThat(spec(endpoints.getFirst())).containsEntry("baseUrl", "https://agent.example.test");

    assertThat(synthesizer.knativeServices(plan, NAMESPACE, STEP_SERVICE_ACCOUNT))
        .allSatisfy(
            service ->
                assertThat(templateAnnotations(service))
                    .containsEntry(
                        "dapr.io/config",
                        Names.daprConfiguration("dispatch-agent", plan.versionId()))
                    .containsEntry("dapr.io/app-id", "dispatch-agent"));
  }

  @Test
  @DisplayName("Dapr 1.18.1 OAuth middleware uses comma-delimited scopes and a narrow path filter")
  void oauthMiddlewareUsesSecretMetadataAndNarrowPathFilter() {
    DeploymentPlan plan = compiler.compile(sharedOAuthDefinition());
    OAuthEndpoint descriptor = plan.oauthEndpoints().getFirst();
    GenericKubernetesResource component =
        synthesizer.oauthMiddlewareComponents(plan, NAMESPACE).getFirst();
    List<Map<String, Object>> metadata = componentMetadata(component);

    assertThat(metadata)
        .contains(
            Map.of(
                "name",
                "clientId",
                "secretKeyRef",
                Map.of("name", "oauthclientid", "key", "value")),
            Map.of(
                "name",
                "clientSecret",
                "secretKeyRef",
                Map.of("name", "oauthclientsecret", "key", "value")),
            Map.of("name", "scopes", "value", "accounts.read,accounts.write"),
            Map.of("name", "tokenURL", "value", "https://identity.example.test/oauth/token"),
            Map.of("name", "headerName", "value", "authorization"),
            Map.of("name", "authStyle", "value", "1"),
            Map.of(
                "name",
                "pathFilter",
                "value",
                "^/v1\\.0/invoke/" + descriptor.name() + "/method(?:/v1/account|/v1/accounts)$"));
    assertThat(metadataEntry(metadata, "clientId")).doesNotContainKey("value");
    assertThat(metadataEntry(metadata, "clientSecret")).doesNotContainKey("value");
    Pattern pathFilter =
        Pattern.compile((String) metadataEntry(metadata, "pathFilter").get("value"));
    assertThat(
            pathFilter
                .matcher("/v1.0/invoke/" + descriptor.name() + "/method/v1/account")
                .matches())
        .isTrue();
    assertThat(
            pathFilter
                .matcher("/v1.0/invoke/" + descriptor.name() + "/method/v1/unrelated")
                .matches())
        .isFalse();
    assertThat(pathFilter.matcher("/v1.0/invoke/other-endpoint/method/v1/account").matches())
        .isFalse();

    String serialized = Serialization.asJson(component);
    assertThat(serialized)
        .contains("oauthclientid", "oauthclientsecret")
        .doesNotContain("correct-horse-battery-staple");
  }

  @Test
  @DisplayName("different OAuth policy content produces distinct version-scoped resource sets")
  void differentOAuthPoliciesProduceDistinctResourceSets() {
    DeploymentPlan plan = compiler.compile(differentOAuthPoliciesDefinition());

    assertThat(plan.oauthEndpoints()).hasSize(2);
    assertThat(synthesizer.oauthHttpEndpoints(plan, NAMESPACE)).hasSize(2);
    assertThat(synthesizer.oauthMiddlewareComponents(plan, NAMESPACE)).hasSize(2);
    assertThat(synthesizer.daprConfigurations(plan, NAMESPACE, ObservabilitySettings.OFF))
        .hasSize(2);
    assertThat(synthesizer.oauthMiddlewareComponents(plan, NAMESPACE))
        .extracting(StackSynthesizerTest::componentMetadata)
        .extracting(metadata -> metadataEntry(metadata, "authStyle").get("value"))
        .containsExactlyInAnyOrder("1", "2");
    assertThat(plan.oauthEndpoints())
        .extracting(OAuthEndpoint::name)
        .doesNotHaveDuplicates()
        .allSatisfy(name -> assertThat(name).startsWith("oauth-policy-split-" + plan.versionId()));
  }

  // ---- orchestrator tracing (observability-orchestrator-tracing) ----

  /** What the chart's dws-tracing renders, as ObservabilityFlags copies it from the cluster. */
  private static final Map<String, Object> TRACING =
      Map.of(
          "samplingRate",
          "1",
          "otel",
          Map.of(
              "endpointAddress", "dws-otel-collector:4318", "isSecure", false, "protocol", "http"));

  private static final ObservabilitySettings ON = new ObservabilitySettings(true, "true", TRACING);

  private static DeploymentPlan orchestratorPlan(
      String workflow, String versionId, Map<String, io.dws.controller.model.EnvValue> env) {
    OrchestratorSpec orchestrator =
        new OrchestratorSpec(
            workflow + "-" + versionId, "sw-orchestrator:1.0", workflow, 8080, 1, env);
    return new DeploymentPlan(
        workflow,
        versionId,
        workflow + "@" + versionId,
        "dws-def-" + workflow + "-" + versionId,
        "spec: text",
        List.of(),
        List.of(),
        orchestrator);
  }

  private static DeploymentPlan orchestratorPlan() {
    // Ordered: the rendered env list follows the map's iteration order.
    Map<String, io.dws.controller.model.EnvValue> env = new LinkedHashMap<>();
    env.put("DAPR_CONFIG_STORE", new Literal("dws-def-order-fulfilment-v1a2b3c4d"));
    env.put("DEFINITION_KEY", new Literal("definition"));
    return orchestratorPlan("order-fulfilment", "v1a2b3c4d", env);
  }

  private static Map<String, String> podAnnotations(Deployment deployment) {
    return deployment.getSpec().getTemplate().getMetadata().getAnnotations();
  }

  private static List<EnvVar> orchestratorEnv(Deployment deployment) {
    return deployment.getSpec().getTemplate().getSpec().getContainers().getFirst().getEnv();
  }

  /**
   * The orchestrator Deployment exactly as rendered with tracing off, by hand: the
   * pre-observability shape plus the dedicated service account.
   */
  private static Deployment todaysOrchestratorDeployment() {
    return new DeploymentBuilder()
        .withNewMetadata()
        .withName("order-fulfilment-v1a2b3c4d")
        .withNamespace(NAMESPACE)
        .withLabels(
            Map.of(
                "dws.io/workflow", "order-fulfilment",
                "dws.io/version", "v1a2b3c4d",
                "dws.io/managed-by", "dws-controller"))
        .withAnnotations(Map.of("dws.io/services", ""))
        .endMetadata()
        .withNewSpec()
        .withReplicas(1)
        .withNewSelector()
        .withMatchLabels(Map.of("app", "order-fulfilment-v1a2b3c4d"))
        .endSelector()
        .withNewTemplate()
        .withNewMetadata()
        .withLabels(
            Map.of(
                "dws.io/workflow", "order-fulfilment",
                "dws.io/version", "v1a2b3c4d",
                "dws.io/managed-by", "dws-controller",
                "app", "order-fulfilment-v1a2b3c4d"))
        .withAnnotations(
            Map.of(
                "dapr.io/enabled", "true",
                "dapr.io/app-id", "order-fulfilment",
                "dapr.io/app-port", "8080"))
        .endMetadata()
        .withNewSpec()
        .withServiceAccountName(SERVICE_ACCOUNT)
        .addNewContainer()
        .withName("orchestrator")
        .withImage("sw-orchestrator:1.0")
        .withEnv(
            new EnvVarBuilder()
                .withName("DAPR_CONFIG_STORE")
                .withValue("dws-def-order-fulfilment-v1a2b3c4d")
                .build(),
            new EnvVarBuilder().withName("DEFINITION_KEY").withValue("definition").build())
        .addNewPort()
        .withContainerPort(8080)
        .endPort()
        .endContainer()
        .endSpec()
        .endTemplate()
        .endSpec()
        .build();
  }

  @Test
  @DisplayName("observability off renders exactly the hand-built pre-observability Deployment")
  void offSettingsRenderTodaysDeployment() {
    DeploymentPlan plan = orchestratorPlan();

    Deployment off =
        synthesizer.orchestratorDeployment(
            plan, NAMESPACE, SERVICE_ACCOUNT, ObservabilitySettings.OFF);

    assertThat(off).isEqualTo(todaysOrchestratorDeployment());
    // Spelled out so a failure names the drifting part rather than a whole-object diff.
    assertThat(podAnnotations(off))
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "dapr.io/enabled", "true",
                "dapr.io/app-id", "order-fulfilment",
                "dapr.io/app-port", "8080"));
    assertThat(orchestratorEnv(off))
        .extracting(EnvVar::getName, EnvVar::getValue)
        .containsExactly(
            tuple("DAPR_CONFIG_STORE", "dws-def-order-fulfilment-v1a2b3c4d"),
            tuple("DEFINITION_KEY", "definition"));
    assertThat(off.getSpec().getTemplate().getSpec().getContainers())
        .extracting(container -> container.getName())
        .containsExactly("orchestrator");
  }

  @Test
  @DisplayName("the three-argument overload renders the same Deployment as OFF settings")
  void threeArgumentOverloadMatchesOffSettings() {
    DeploymentPlan plan = orchestratorPlan();

    assertThat(synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT))
        .isEqualTo(
            synthesizer.orchestratorDeployment(
                plan, NAMESPACE, SERVICE_ACCOUNT, ObservabilitySettings.OFF))
        .isEqualTo(todaysOrchestratorDeployment());
  }

  @Test
  @DisplayName("enabled stamps targeted injection and the tracing Configuration reference")
  void enabledStampsTargetedInjection() {
    Deployment deployment =
        synthesizer.orchestratorDeployment(orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ON);

    assertThat(podAnnotations(deployment))
        .containsEntry("instrumentation.opentelemetry.io/inject-java", "true")
        .containsEntry("instrumentation.opentelemetry.io/container-names", "orchestrator")
        .containsEntry("dapr.io/config", "order-fulfilment-v1a2b3c4d-cfg")
        .containsEntry("dapr.io/enabled", "true")
        .containsEntry("dapr.io/app-id", "order-fulfilment")
        .containsEntry("dapr.io/app-port", "8080")
        .hasSize(6);
    assertThat(deployment.getSpec().getTemplate().getSpec().getContainers())
        .extracting(container -> container.getName())
        .containsExactly("orchestrator");
  }

  @Test
  @DisplayName("enabled carries a custom Instrumentation reference into inject-java")
  void enabledCarriesCustomInstrumentationReference() {
    Deployment deployment =
        synthesizer.orchestratorDeployment(
            orchestratorPlan(),
            NAMESPACE,
            SERVICE_ACCOUNT,
            new ObservabilitySettings(true, "dws-system/dws-instrumentation", TRACING));

    assertThat(podAnnotations(deployment))
        .containsEntry(
            "instrumentation.opentelemetry.io/inject-java", "dws-system/dws-instrumentation");
  }

  @Test
  @DisplayName("enabled asserts service name and workflow identity, with no node or sampling input")
  void enabledAssertsIdentityValues() {
    Deployment deployment =
        synthesizer.orchestratorDeployment(orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ON);

    List<EnvVar> env = orchestratorEnv(deployment);
    assertThat(envVar(env, "OTEL_SERVICE_NAME").getValue()).isEqualTo("order-fulfilment");
    assertThat(envVar(env, "OTEL_RESOURCE_ATTRIBUTES").getValue())
        .isEqualTo("dws.workflow.name=order-fulfilment,dws.workflow.version=v1a2b3c4d");
    assertThat(env)
        .extracting(EnvVar::getName)
        .noneMatch(name -> name.contains("dws.node") || name.contains("SAMPLER"));
    assertThat(podAnnotations(deployment).keySet())
        .noneMatch(key -> key.contains("dws.node") || key.toLowerCase().contains("sampl"));
    assertThat(envVar(env, "OTEL_RESOURCE_ATTRIBUTES").getValue())
        .doesNotContain("dws.node")
        .doesNotContain("service.name");
  }

  @Test
  @DisplayName("identity values are percent-encoded so ',' and '=' never split the list")
  void identityValuesArePercentEncoded() {
    DeploymentPlan plan = orchestratorPlan("a,b=c", "v1,2=3", Map.of());

    String attributes =
        envVar(
                orchestratorEnv(
                    synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON)),
                "OTEL_RESOURCE_ATTRIBUTES")
            .getValue();

    assertThat(attributes).isEqualTo("dws.workflow.name=a%2Cb%3Dc,dws.workflow.version=v1%2C2%3D3");
    assertThat(attributes.split(",")).hasSize(2);
  }

  @Test
  @DisplayName("a literal percent sign is encoded too, so decoding is lossless")
  void percentSignIsEncoded() {
    DeploymentPlan plan = orchestratorPlan("50%off", "v1", Map.of());

    String attributes =
        envVar(
                orchestratorEnv(
                    synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON)),
                "OTEL_RESOURCE_ATTRIBUTES")
            .getValue();

    assertThat(attributes).startsWith("dws.workflow.name=50%25off,");
  }

  @Test
  @DisplayName("existing resource attributes are appended to and an existing service name is kept")
  void appendsToExistingResourceAttributes() {
    Map<String, io.dws.controller.model.EnvValue> env = new LinkedHashMap<>();
    env.put("OTEL_RESOURCE_ATTRIBUTES", new Literal("team=x"));
    env.put("OTEL_SERVICE_NAME", new Literal("custom-name"));
    DeploymentPlan plan = orchestratorPlan("order-fulfilment", "v1a2b3c4d", env);

    List<EnvVar> rendered =
        orchestratorEnv(synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON));

    assertThat(envVar(rendered, "OTEL_RESOURCE_ATTRIBUTES").getValue())
        .isEqualTo("team=x,dws.workflow.name=order-fulfilment,dws.workflow.version=v1a2b3c4d");
    assertThat(envVar(rendered, "OTEL_SERVICE_NAME").getValue()).isEqualTo("custom-name");
    assertThat(rendered)
        .extracting(EnvVar::getName)
        .filteredOn(name -> name.startsWith("OTEL_"))
        .containsExactlyInAnyOrder("OTEL_RESOURCE_ATTRIBUTES", "OTEL_SERVICE_NAME");
  }

  @Test
  @DisplayName("json log format with observability off renders exactly today's Deployment")
  void jsonLogFormatWithSettingsOffRendersTodaysDeployment() {
    assertThat(
            synthesizer.orchestratorDeployment(
                orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ObservabilitySettings.OFF, "json"))
        .isEqualTo(todaysOrchestratorDeployment());
  }

  @ParameterizedTest
  @ValueSource(strings = {"json", "JSON", " json "})
  @DisplayName("instrumented plus a json controller format stamps DWS_LOG_FORMAT=json")
  void instrumentedWithJsonFormatStampsLogFormat(String controllerFormat) {
    Deployment deployment =
        synthesizer.orchestratorDeployment(
            orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ON, controllerFormat);

    List<EnvVar> env = orchestratorEnv(deployment);
    assertThat(envVar(env, "DWS_LOG_FORMAT").getValue()).isEqualTo("json");
    assertThat(env).extracting(EnvVar::getName).filteredOn("DWS_LOG_FORMAT"::equals).hasSize(1);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "text", "yaml"})
  @DisplayName("instrumented without a json controller format stamps nothing")
  void instrumentedWithTextOrAbsentFormatStampsNothing(String controllerFormat) {
    List<EnvVar> env =
        orchestratorEnv(
            synthesizer.orchestratorDeployment(
                orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ON, controllerFormat));

    assertThat(env).extracting(EnvVar::getName).doesNotContain("DWS_LOG_FORMAT");
    // And the form that takes no format at all is the same as text.
    assertThat(
            synthesizer.orchestratorDeployment(orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ON))
        .isEqualTo(
            synthesizer.orchestratorDeployment(
                orchestratorPlan(), NAMESPACE, SERVICE_ACCOUNT, ON, "text"));
  }

  @Test
  @DisplayName("an existing DWS_LOG_FORMAT, literal or secret-sourced, is never overwritten")
  void existingLogFormatIsKept() {
    for (io.dws.controller.model.EnvValue existing :
        List.of(new Literal("text"), new SecretKeyRef("log-config", "format"))) {
      DeploymentPlan plan = orchestratorPlan("wf", "v1", Map.of("DWS_LOG_FORMAT", existing));

      List<EnvVar> rendered =
          orchestratorEnv(
              synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON, "json"));

      assertThat(rendered)
          .extracting(EnvVar::getName)
          .filteredOn("DWS_LOG_FORMAT"::equals)
          .hasSize(1);
      EnvVar kept = envVar(rendered, "DWS_LOG_FORMAT");
      if (existing instanceof Literal) {
        assertThat(kept.getValue()).isEqualTo("text");
      } else {
        assertThat(kept.getValueFrom().getSecretKeyRef().getName()).isEqualTo("log-config");
      }
    }
  }

  @Test
  @DisplayName("a blank existing resource-attributes value gains no leading comma")
  void blankExistingResourceAttributesGainNoLeadingComma() {
    DeploymentPlan plan =
        orchestratorPlan("wf", "v1", Map.of("OTEL_RESOURCE_ATTRIBUTES", new Literal("  ")));

    assertThat(
            envVar(
                    orchestratorEnv(
                        synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON)),
                    "OTEL_RESOURCE_ATTRIBUTES")
                .getValue())
        .isEqualTo("dws.workflow.name=wf,dws.workflow.version=v1");
  }

  @Test
  @DisplayName("a secret-sourced resource-attributes value is left untouched")
  void secretSourcedResourceAttributesAreLeftUntouched() {
    DeploymentPlan plan =
        orchestratorPlan(
            "wf",
            "v1",
            Map.of("OTEL_RESOURCE_ATTRIBUTES", new SecretKeyRef("otel-attrs", "value")));

    List<EnvVar> rendered =
        orchestratorEnv(synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON));

    EnvVar attributes = envVar(rendered, "OTEL_RESOURCE_ATTRIBUTES");
    assertThat(attributes.getValue()).isNull();
    assertThat(attributes.getValueFrom().getSecretKeyRef().getName()).isEqualTo("otel-attrs");
    assertThat(rendered)
        .extracting(EnvVar::getName)
        .filteredOn(name -> name.equals("OTEL_RESOURCE_ATTRIBUTES"))
        .hasSize(1);
  }

  @Test
  @DisplayName("a secret-sourced resource-attributes value logs exactly one WARN per synthesis")
  void secretSourcedResourceAttributesLogOneWarning() {
    DeploymentPlan plan =
        orchestratorPlan(
            "wf",
            "v1",
            Map.of("OTEL_RESOURCE_ATTRIBUTES", new SecretKeyRef("otel-attrs", "value")));

    try (LogCapture logs = new LogCapture(StackSynthesizer.class)) {
      synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON);

      assertThat(logs.at(Level.WARNING)).hasSize(1);
      assertThat(LogCapture.message(logs.at(Level.WARNING).getFirst()))
          .contains("OTEL_RESOURCE_ATTRIBUTES", "Secret", "wf-v1");
    }
  }

  @Test
  @DisplayName("literal resource attributes and tracing off log no WARN")
  void literalResourceAttributesAndOffLogNoWarning() {
    DeploymentPlan plan =
        orchestratorPlan("wf", "v1", Map.of("OTEL_RESOURCE_ATTRIBUTES", new Literal("team=x")));
    DeploymentPlan secret =
        orchestratorPlan(
            "wf", "v1", Map.of("OTEL_RESOURCE_ATTRIBUTES", new SecretKeyRef("otel-attrs", "v")));

    try (LogCapture logs = new LogCapture(StackSynthesizer.class)) {
      synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON);
      synthesizer.orchestratorDeployment(
          secret, NAMESPACE, SERVICE_ACCOUNT, ObservabilitySettings.OFF);

      assertThat(logs.at(Level.WARNING)).isEmpty();
    }
  }

  @Test
  @DisplayName("tracing only: the orchestrator's one Configuration is the chart's tracing block")
  void tracingOnlyConfigurationCopiesTheTracingBlock() {
    DeploymentPlan plan = orchestratorPlan();

    List<GenericKubernetesResource> configurations =
        synthesizer.daprConfigurations(plan, NAMESPACE, ON);

    assertThat(configurations).hasSize(1);
    GenericKubernetesResource configuration = configurations.getFirst();
    assertThat(configuration.getMetadata().getName()).isEqualTo("order-fulfilment-v1a2b3c4d-cfg");
    assertThat(configuration.getMetadata().getLabels())
        .containsEntry(Labels.WORKFLOW, "order-fulfilment")
        .containsEntry(Labels.VERSION, "v1a2b3c4d");
    assertThat(spec(configuration)).containsOnlyKeys("tracing").containsEntry("tracing", TRACING);
    assertThat(
            podAnnotations(
                synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, ON)))
        .containsEntry("dapr.io/config", configuration.getMetadata().getName());
  }

  @Test
  @DisplayName("tracing off and no OAuth: no Configuration and no dapr.io/config annotation")
  void workloadsNeedingNothingGetNoConfiguration() {
    DeploymentPlan plan = orchestratorPlan();

    assertThat(synthesizer.daprConfigurations(plan, NAMESPACE, ObservabilitySettings.OFF))
        .isEmpty();
    assertThat(podAnnotations(synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT)))
        .doesNotContainKey("dapr.io/config");
  }

  @Test
  @DisplayName("enabled settings without a tracing block add injection but no Configuration")
  void enabledWithoutTracingBlockRendersNoConfiguration() {
    DeploymentPlan plan = orchestratorPlan();
    ObservabilitySettings noBlock = new ObservabilitySettings(true, "true");

    assertThat(synthesizer.daprConfigurations(plan, NAMESPACE, noBlock)).isEmpty();
    assertThat(
            podAnnotations(
                synthesizer.orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT, noBlock)))
        .doesNotContainKey("dapr.io/config");
  }

  @Test
  @DisplayName("OAuth only: step Configurations hold handlers, tracing stays on the orchestrator")
  void oauthOnlyConfigurationHoldsHandlersWithoutTracing() {
    DeploymentPlan plan = compiler.compile(sharedOAuthDefinition());

    List<GenericKubernetesResource> configurations =
        synthesizer.daprConfigurations(plan, NAMESPACE, ON);

    assertThat(configurations)
        .extracting(configuration -> configuration.getMetadata().getName())
        .containsExactly(
            Names.daprConfiguration("get-account", plan.versionId()),
            Names.daprConfiguration("list-accounts", plan.versionId()),
            Names.daprConfiguration(plan.workflow(), plan.versionId()));
    assertThat(spec(configurations.get(0))).containsOnlyKeys("httpPipeline");
    assertThat(spec(configurations.get(1))).containsOnlyKeys("httpPipeline");
    assertThat(spec(configurations.get(2))).containsOnlyKeys("tracing");
  }

  @Test
  @DisplayName("a workload with OAuth handlers and tracing gets both in a single Configuration")
  void oauthAndTracingShareOneConfiguration() {
    DeploymentPlan plan = compiler.compile(sharedOAuthDefinition());
    OAuthEndpoint endpoint = plan.oauthEndpoints().getFirst();

    SidecarConfiguration merged =
        SidecarConfiguration.forWorkload(plan, "get-account", "get-account", TRACING).orElseThrow();

    assertThat(merged.name()).isEqualTo(Names.daprConfiguration("get-account", plan.versionId()));
    assertThat(merged.httpPipeline())
        .containsExactly(
            new SidecarConfiguration.HttpPipelineHandler(
                endpoint.name(), SidecarConfiguration.OAUTH_MIDDLEWARE_TYPE));
    assertThat(merged.tracing()).isEqualTo(TRACING);
  }

  @Test
  @DisplayName("pipeline handlers are ordered by name, whatever order the endpoints arrive in")
  void pipelineHandlersAreDeterministicallyOrdered() {
    OAuthEndpoint zulu = oauthEndpoint("wf-v1-oauth-zzzzzzzz");
    OAuthEndpoint alpha = oauthEndpoint("wf-v1-oauth-aaaaaaaa");
    DeploymentPlan forward = planWithEndpoints(List.of(zulu, alpha));
    DeploymentPlan reverse = planWithEndpoints(List.of(alpha, zulu));

    SidecarConfiguration first =
        SidecarConfiguration.forWorkload(forward, "step", "step", Map.of()).orElseThrow();
    SidecarConfiguration second =
        SidecarConfiguration.forWorkload(reverse, "step", "step", Map.of()).orElseThrow();

    assertThat(first).isEqualTo(second);
    assertThat(first.httpPipeline())
        .extracting(SidecarConfiguration.HttpPipelineHandler::name)
        .containsExactly("wf-v1-oauth-aaaaaaaa", "wf-v1-oauth-zzzzzzzz");
  }

  @Test
  @DisplayName("a step scoped to two endpoints keeps both handlers instead of the first")
  void stepWithTwoEndpointsKeepsBothHandlers() {
    DeploymentPlan plan =
        planWithEndpoints(
            List.of(oauthEndpoint("wf-v1-oauth-bbbbbbbb"), oauthEndpoint("wf-v1-oauth-aaaaaaaa")));

    GenericKubernetesResource configuration =
        synthesizer.daprConfigurations(plan, NAMESPACE, ObservabilitySettings.OFF).getFirst();

    assertThat(httpHandlers(configuration))
        .extracting(handler -> handler.get("name"))
        .containsExactly("wf-v1-oauth-aaaaaaaa", "wf-v1-oauth-bbbbbbbb");
    assertThat(
            templateAnnotations(
                synthesizer.knativeServices(plan, NAMESPACE, STEP_SERVICE_ACCOUNT).getFirst()))
        .containsEntry("dapr.io/config", configuration.getMetadata().getName());
  }

  @Test
  @DisplayName("synthesizing the same plan twice renders identical Configurations")
  void configurationsAreDeterministic() {
    DeploymentPlan plan = compiler.compile(differentOAuthPoliciesDefinition());

    assertThat(synthesizer.daprConfigurations(plan, NAMESPACE, ON))
        .isEqualTo(synthesizer.daprConfigurations(plan, NAMESPACE, ON));
  }

  @Test
  @DisplayName("Configuration names stay within 63 characters and remain distinct when truncated")
  void configurationNamesAreBounded() {
    String longStep = "a".repeat(60);
    String otherStep = "a".repeat(59) + "b";

    String first = Names.daprConfiguration(longStep, "v1a2b3c4d");
    String second = Names.daprConfiguration(otherStep, "v1a2b3c4d");

    assertThat(first).hasSizeLessThanOrEqualTo(63).endsWith("-cfg");
    assertThat(second).hasSizeLessThanOrEqualTo(63).isNotEqualTo(first);
    assertThat(first).isEqualTo(Names.daprConfiguration(longStep, "v1a2b3c4d"));
    assertThat(Names.daprConfiguration("get-account", "v1a2b3c4d"))
        .isEqualTo("get-account-v1a2b3c4d-cfg");
  }

  @Test
  @DisplayName(
      "signature-level isolation: only the orchestrator and its Configuration take settings")
  void onlyOrchestratorSynthesisMethodsAcceptSettings() {
    assertThat(StackSynthesizer.class.getDeclaredMethods())
        .filteredOn(method -> !method.isSynthetic())
        .filteredOn(
            method ->
                java.util.Arrays.asList(method.getParameterTypes())
                    .contains(ObservabilitySettings.class))
        .extracting(method -> method.getName())
        .containsOnly(
            "orchestratorDeployment",
            "orchestratorAnnotations",
            "orchestratorConfiguration",
            "daprConfigurations");
  }

  private static OAuthEndpoint oauthEndpoint(String name) {
    return new OAuthEndpoint(
        name,
        "https://api.example.test",
        java.util.Set.of("/v1/account"),
        java.util.Set.of("step"),
        null);
  }

  private static DeploymentPlan planWithEndpoints(List<OAuthEndpoint> endpoints) {
    OrchestratorSpec orchestrator =
        new OrchestratorSpec("wf-v1", "sw-orchestrator:1.0", "wf", 8080, 1, Map.of());
    return new DeploymentPlan(
        "wf",
        "v1",
        "wf@v1",
        "dws-def-wf-v1",
        "spec: text",
        List.of(new StepService("step", TaskKind.CALL_HTTP, "sw-call-http:1.0", Map.of())),
        List.of(),
        orchestrator,
        endpoints);
  }

  private Map<String, String> synthesizeStepAnnotations(TaskKind kind) {
    StepService step =
        new StepService("sync-inventory", kind, "ghcr.io/tonylibs/step:latest", Map.of());
    GenericKubernetesResource service =
        synthesizer.knativeServices(planWith(step), NAMESPACE, STEP_SERVICE_ACCOUNT).get(0);
    return templateAnnotations(service);
  }

  @Test
  @DisplayName("a per-image override moves only its kind to the override account with its secrets")
  void pullSecretOverrideIsolatesItsKind() {
    DeploymentPlan plan =
        planWithSteps(
            new StepService("fetch-items", TaskKind.CALL_HTTP, "sw-call-http:1.0", Map.of()),
            new StepService("read-spec", TaskKind.CALL_OPENAPI, "sw-call-openapi:1.0", Map.of()));
    ImagePullSecretPolicy policy =
        new ImagePullSecretPolicy(Map.of(TaskKind.CALL_HTTP, List.of("http-cred", "mirror")));

    Map<String, GenericKubernetesResource> services =
        byName(
            synthesizer.knativeServices(
                plan, NAMESPACE, STEP_SERVICE_ACCOUNT, OVERRIDE_SERVICE_ACCOUNT, policy));

    assertThat(templateSpec(services.get("fetch-items")))
        .containsEntry("serviceAccountName", OVERRIDE_SERVICE_ACCOUNT)
        .containsEntry(
            "imagePullSecrets", List.of(Map.of("name", "http-cred"), Map.of("name", "mirror")));
    assertThat(templateSpec(services.get("read-spec")))
        .containsEntry("serviceAccountName", STEP_SERVICE_ACCOUNT)
        .doesNotContainKey("imagePullSecrets");

    PodSpec orchestrator =
        synthesizer
            .orchestratorDeployment(plan, NAMESPACE, SERVICE_ACCOUNT)
            .getSpec()
            .getTemplate()
            .getSpec();
    assertThat(orchestrator.getServiceAccountName()).isEqualTo(SERVICE_ACCOUNT);
    assertThat(orchestrator.getImagePullSecrets()).isNullOrEmpty();
  }

  @Test
  @DisplayName("an explicit empty override uses the override account with no pod pull secrets")
  void emptyPullSecretOverrideUsesOverrideAccountOnly() {
    DeploymentPlan plan =
        planWithSteps(
            new StepService("sync", TaskKind.RUN_SHELL, "sw-run-shell:1.0", Map.of()),
            new StepService("fetch", TaskKind.CALL_HTTP, "sw-call-http:1.0", Map.of()));
    ImagePullSecretPolicy policy = new ImagePullSecretPolicy(Map.of(TaskKind.RUN_SHELL, List.of()));

    Map<String, GenericKubernetesResource> services =
        byName(
            synthesizer.knativeServices(
                plan, NAMESPACE, STEP_SERVICE_ACCOUNT, OVERRIDE_SERVICE_ACCOUNT, policy));

    assertThat(templateSpec(services.get("sync")))
        .containsEntry("serviceAccountName", OVERRIDE_SERVICE_ACCOUNT)
        .doesNotContainKey("imagePullSecrets");
    assertThat(templateSpec(services.get("fetch")))
        .containsEntry("serviceAccountName", STEP_SERVICE_ACCOUNT)
        .doesNotContainKey("imagePullSecrets");
  }

  @ParameterizedTest
  @EnumSource(TaskKind.class)
  @DisplayName("every deployable kind honours its own override and no other kind's")
  void everyKindHonoursItsOverride(TaskKind kind) {
    StepService step = new StepService("sync-inventory", kind, "sw-step:1.0", Map.of());
    ImagePullSecretPolicy policy = new ImagePullSecretPolicy(Map.of(kind, List.of("cred")));
    TaskKind other = TaskKind.values()[(kind.ordinal() + 1) % TaskKind.values().length];
    ImagePullSecretPolicy otherPolicy = new ImagePullSecretPolicy(Map.of(other, List.of("cred")));

    Map<String, Object> overridden =
        templateSpec(
            synthesizer
                .knativeServices(
                    planWith(step),
                    NAMESPACE,
                    STEP_SERVICE_ACCOUNT,
                    OVERRIDE_SERVICE_ACCOUNT,
                    policy)
                .getFirst());
    Map<String, Object> untouched =
        templateSpec(
            synthesizer
                .knativeServices(
                    planWith(step),
                    NAMESPACE,
                    STEP_SERVICE_ACCOUNT,
                    OVERRIDE_SERVICE_ACCOUNT,
                    otherPolicy)
                .getFirst());

    assertThat(overridden)
        .containsEntry("serviceAccountName", OVERRIDE_SERVICE_ACCOUNT)
        .containsEntry("imagePullSecrets", List.of(Map.of("name", "cred")));
    assertThat(untouched)
        .containsEntry("serviceAccountName", STEP_SERVICE_ACCOUNT)
        .doesNotContainKey("imagePullSecrets");
  }

  @Test
  @DisplayName("the three-argument overload renders no pod pull secrets on the default account")
  void defaultOverloadKeepsDefaultAccount() {
    StepService step = new StepService("sync", TaskKind.CALL_HTTP, "sw-call-http:1.0", Map.of());

    assertThat(
            templateSpec(
                synthesizer
                    .knativeServices(planWith(step), NAMESPACE, STEP_SERVICE_ACCOUNT)
                    .getFirst()))
        .containsEntry("serviceAccountName", STEP_SERVICE_ACCOUNT)
        .doesNotContainKey("imagePullSecrets");
  }

  private static Map<String, GenericKubernetesResource> byName(
      List<GenericKubernetesResource> services) {
    Map<String, GenericKubernetesResource> result = new LinkedHashMap<>();
    services.forEach(service -> result.put(service.getMetadata().getName(), service));
    return result;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> templateSpec(GenericKubernetesResource service) {
    Map<String, Object> spec = (Map<String, Object>) service.getAdditionalProperties().get("spec");
    Map<String, Object> template = (Map<String, Object>) spec.get("template");
    return (Map<String, Object>) template.get("spec");
  }

  private static DeploymentPlan planWithSteps(StepService... steps) {
    DeploymentPlan single = planWith(steps[0]);
    return new DeploymentPlan(
        single.workflow(),
        single.versionId(),
        single.version(),
        single.definitionResource(),
        single.specText(),
        List.of(steps),
        List.of(),
        single.orchestrator());
  }

  private static DeploymentPlan planWith(StepService step) {
    OrchestratorSpec orchestrator =
        new OrchestratorSpec(
            "order-orchestrator",
            "ghcr.io/tonylibs/dws-orchestrator:latest",
            "order",
            8080,
            1,
            Map.of());
    return new DeploymentPlan(
        "order",
        "vabc12345",
        "order@vabc12345",
        "dws-def-order-vabc12345",
        "spec: text",
        List.of(step),
        List.of(),
        orchestrator);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, String> templateAnnotations(GenericKubernetesResource service) {
    Map<String, Object> spec = (Map<String, Object>) service.getAdditionalProperties().get("spec");
    Map<String, Object> template = (Map<String, Object>) spec.get("template");
    Map<String, Object> metadata = (Map<String, Object>) template.get("metadata");
    return (Map<String, String>) metadata.get("annotations");
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> containerEnv(GenericKubernetesResource service) {
    Map<String, Object> spec = (Map<String, Object>) service.getAdditionalProperties().get("spec");
    Map<String, Object> template = (Map<String, Object>) spec.get("template");
    Map<String, Object> templateSpec = (Map<String, Object>) template.get("spec");
    Map<String, Object> container =
        ((List<Map<String, Object>>) templateSpec.get("containers")).getFirst();
    return (List<Map<String, Object>>) container.get("env");
  }

  private static EnvVar envVar(List<EnvVar> env, String name) {
    return env.stream().filter(value -> name.equals(value.getName())).findFirst().orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> spec(GenericKubernetesResource resource) {
    return (Map<String, Object>) resource.getAdditionalProperties().get("spec");
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> componentMetadata(GenericKubernetesResource component) {
    return (List<Map<String, Object>>) spec(component).get("metadata");
  }

  private static Map<String, Object> metadataEntry(
      List<Map<String, Object>> metadata, String name) {
    return metadata.stream()
        .filter(entry -> name.equals(entry.get("name")))
        .findFirst()
        .orElseThrow();
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> httpHandlers(GenericKubernetesResource configuration) {
    Map<String, Object> pipeline = (Map<String, Object>) spec(configuration).get("httpPipeline");
    return (List<Map<String, Object>>) pipeline.get("handlers");
  }

  private static String sharedOAuthDefinition() {
    return """
        document:
          dsl: '1.0.0'
          namespace: default
          name: oauth-resource-sharing
          version: '1.0.0'
        use:
          secrets: [oauthclientid, oauthclientsecret]
          authentications:
            accounts:
              oauth2:
                authority: https://identity.example.test
                grant: client_credentials
                client:
                  id: ${ $secrets.oauthclientid }
                  secret: ${ $secrets.oauthclientsecret }
                endpoints:
                  token: /oauth/token
                scopes: [accounts.write, accounts.read, accounts.read]
        do:
          - getAccount:
              call: http
              with:
                method: get
                endpoint:
                  uri: https://api.example.test/v1/account
                  authentication:
                    use: accounts
          - listAccounts:
              call: http
              with:
                method: get
                endpoint:
                  uri: https://api.example.test/v1/accounts
                  authentication:
                    use: accounts
        """;
  }

  private static String a2aServerOAuthDefinition() {
    return """
        document:
          dsl: '1.0.0'
          namespace: default
          name: a2a-oauth-resource-sharing
          version: '1.0.0'
        use:
          secrets: [oauthclientid, oauthclientsecret]
        do:
          - dispatchAgent:
              call: a2a
              with:
                server:
                  uri: https://agent.example.test/rpc
                  authentication:
                    oauth2:
                      authority: https://identity.example.test
                      grant: client_credentials
                      client:
                        id: ${ $secrets.oauthclientid }
                        secret: ${ $secrets.oauthclientsecret }
                      scopes: [agent.invoke]
                method: message/send
        """;
  }

  private static String differentOAuthPoliciesDefinition() {
    return """
        document:
          dsl: '1.0.0'
          namespace: default
          name: oauth-policy-split
          version: '1.0.0'
        use:
          secrets: [oauthclientid, oauthclientsecret]
          authentications:
            reader:
              oauth2:
                authority: https://identity.example.test
                grant: client_credentials
                client:
                  id: ${ $secrets.oauthclientid }
                  secret: ${ $secrets.oauthclientsecret }
                endpoints:
                  token: /oauth/token
                scopes: [accounts.read]
            writer:
              oauth2:
                authority: https://identity.example.test
                grant: client_credentials
                client:
                  id: ${ $secrets.oauthclientid }
                  secret: ${ $secrets.oauthclientsecret }
                  authentication: client_secret_basic
                endpoints:
                  token: /oauth/token
                scopes: [accounts.write]
        do:
          - getAccount:
              call: http
              with:
                method: get
                endpoint:
                  uri: https://api.example.test/v1/account
                  authentication:
                    use: reader
          - updateAccount:
              call: http
              with:
                method: post
                endpoint:
                  uri: https://api.example.test/v1/account
                  authentication:
                    use: writer
        """;
  }

  private static String noSecretDefinition() {
    return """
        document:
          dsl: '1.0.0'
          namespace: default
          name: no-secret
          version: '1.0.0'
        do:
          - getAccount:
              call: http
              with:
                method: get
                endpoint: https://api.example.test/v1/account
        """;
  }

  @SuppressWarnings("unchecked")
  private static List<String> scopesOf(GenericKubernetesResource policy) {
    return (List<String>) policy.getAdditionalProperties().get("scopes");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> firstRuleOf(GenericKubernetesResource policy) {
    Map<String, Object> spec = (Map<String, Object>) policy.getAdditionalProperties().get("spec");
    return ((List<Map<String, Object>>) spec.get("rules")).get(0);
  }

  @SuppressWarnings("unchecked")
  private static List<String> callerAppIds(Map<String, Object> rule) {
    // Serialized CRD key is appID; read whichever single value each caller entry carries so the
    // assertion is robust to the exact key casing the generated model emits.
    return ((List<Map<String, Object>>) rule.get("callers"))
        .stream().map(caller -> String.valueOf(caller.values().iterator().next())).toList();
  }

  @SuppressWarnings("unchecked")
  private static List<String> activityNames(Map<String, Object> rule) {
    return ((List<Map<String, Object>>) rule.get("activities"))
        .stream().map(activity -> String.valueOf(activity.get("name"))).toList();
  }

  // ---- trigger ConfigMap (scheduling Phase 6a) ------------------------------

  private static String orderSync(String schedule) {
    return """
        document:
          dsl: '1.0.0'
          namespace: test
          name: order-sync
          version: '1.0.0'
        %s
        do:
          - noop:
              set:
                done: true
        """
        .formatted(schedule);
  }

  @Test
  @DisplayName("a scheduled plan renders one labeled, immutable trigger ConfigMap")
  void scheduledPlanRendersTriggerConfigMap() {
    DeploymentPlan plan =
        compiler.compile(orderSync("schedule: { every: { hours: 1, minutes: 30 } }"));

    ConfigMap trigger = synthesizer.triggerConfigMap(plan, NAMESPACE).orElseThrow();

    assertThat(trigger.getMetadata().getName())
        .isEqualTo("dws-trigger-order-sync-" + plan.versionId());
    assertThat(trigger.getMetadata().getNamespace()).isEqualTo(NAMESPACE);
    assertThat(trigger.getMetadata().getLabels())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                "dws.io/workflow", "order-sync",
                "dws.io/version", plan.versionId(),
                "dws.io/managed-by", "dws-controller",
                "dws.io/trigger", "time"));
    assertThat(trigger.getImmutable()).isTrue();
    assertThat(trigger.getData())
        .containsOnlyKeys("trigger.json")
        .containsEntry(
            "trigger.json",
            "{\"workflow\":\"order-sync\",\"version\":\""
                + plan.versionId()
                + "\",\"appId\":\""
                + plan.orchestrator().appId()
                + "\",\"kind\":\"every\",\"schedule\":\"PT1H30M\"}");
  }

  @Test
  @DisplayName("an unscheduled plan renders no trigger ConfigMap")
  void unscheduledPlanRendersNoTriggerConfigMap() {
    DeploymentPlan plan = compiler.compile(orderSync(""));

    assertThat(synthesizer.triggerConfigMap(plan, NAMESPACE)).isEmpty();
  }
}
