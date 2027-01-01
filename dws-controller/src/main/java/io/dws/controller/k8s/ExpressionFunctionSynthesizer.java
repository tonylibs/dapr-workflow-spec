package io.dws.controller.k8s;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import imports.dev.knative.serving.Service;
import imports.dev.knative.serving.ServiceProps;
import imports.dev.knative.serving.ServiceSpec;
import imports.dev.knative.serving.ServiceSpecTemplate;
import imports.dev.knative.serving.ServiceSpecTemplateMetadata;
import imports.dev.knative.serving.ServiceSpecTemplateSpec;
import imports.dev.knative.serving.ServiceSpecTemplateSpecContainers;
import imports.dev.knative.serving.ServiceSpecTemplateSpecContainersEnv;
import imports.dev.knative.serving.ServiceSpecTemplateSpecContainersEnvValueFrom;
import imports.dev.knative.serving.ServiceSpecTemplateSpecContainersEnvValueFromSecretKeyRef;
import imports.dev.knative.serving.ServiceSpecTemplateSpecContainersPorts;
import imports.io.dapr.Component;
import imports.io.dapr.ComponentProps;
import imports.io.dapr.ComponentSpec;
import io.dws.controller.compile.Names;
import io.dws.controller.compile.jq.ExpressionSite;
import io.dws.controller.config.DwsConfig;
import io.dws.controller.logging.StructuredLogging;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.cdk8s.ApiObjectMetadata;
import org.cdk8s.Chart;
import org.cdk8s.Testing;

/**
 * Renders the resources of a plan's {@code dws-jq} functions (ADR 0016): per function a Knative
 * Service and a Dapr Configuration, plus one secret store Component when any site reads {@code
 * $secrets}. All of them carry the version's labels, so they are collected with the version.
 */
@ApplicationScoped
public class ExpressionFunctionSynthesizer {

  /** Dapr's built-in Kubernetes secret store, open to every sidecar unless it is scoped. */
  private static final String BUILT_IN_SECRET_STORE = "kubernetes";

  /** Per-evaluation limit handed to {@code dws-jq}; a Go duration. */
  private static final String EVALUATION_TIMEOUT = "5s";

  /** Kubelet expands {@code $(VAR)} and reduces {@code $$} in env values. */
  private static final Pattern EXPANDABLE_DOLLAR = Pattern.compile("\\$(?=[$(])");

  /** Env names and Secret key fixed by Dapr's app API token authentication. */
  private static final String APP_TOKEN_ENV = "APP_API_TOKEN";

  private static final String APP_TOKEN_KEY = "token";
  private static final String APP_TOKEN_SECRET = "dapr.io/app-token-secret";

  private static final ObjectMapper JSON = new ObjectMapper();

  private final DwsConfig config;

  public ExpressionFunctionSynthesizer(DwsConfig config) {
    this.config = config;
  }

  /** The Secret with the functions' app API token; empty when none is configured. */
  Optional<String> appTokenSecret() {
    return config.jq().appTokenSecret().map(String::strip).filter(name -> !name.isEmpty());
  }

  /** One Configuration per function: who may invoke it and which secrets it may read. */
  public List<GenericKubernetesResource> configurations(DeploymentPlan plan, String namespace) {
    return plan.expressionFunctions().stream()
        .map(
            function ->
                DaprConfigurationRenderer.render(
                    plan, sidecar(plan, function, namespace), namespace))
        .toList();
  }

  /** The version's secret store, scoped to the sites that read secrets; empty when none does. */
  public Optional<GenericKubernetesResource> secretStore(DeploymentPlan plan, String namespace) {
    List<String> readers =
        plan.expressionFunctions().stream()
            .map(ExpressionFunction::site)
            .filter(site -> !site.secrets().isEmpty())
            .map(ExpressionSite::appId)
            .toList();
    if (readers.isEmpty()) {
      return Optional.empty();
    }
    String name = Names.secretStore(plan.definitionResource());
    Chart chart = Testing.chart();
    new Component(
        chart,
        name,
        ComponentProps.builder()
            .metadata(metadata(name, namespace, Labels.forPlan(plan)))
            .scopes(readers)
            .spec(
                ComponentSpec.builder()
                    .type("secretstores.kubernetes")
                    .version("v1")
                    .metadata(List.of())
                    .build())
            .build());
    return Optional.of(DynamicResources.fromChart(chart));
  }

  /** One Dapr-enabled Knative Service per function, named after the site's app ID. */
  public List<GenericKubernetesResource> services(DeploymentPlan plan, String namespace) {
    return plan.expressionFunctions().stream()
        .map(function -> service(plan, function.site(), namespace))
        .toList();
  }

  /**
   * The Knative {@code min-scale} of an expression function, the only place it is decided. Dapr
   * invocation cannot wake a revision scaled to zero, so every site keeps one pod until roadmap row
   * 2.0d defines which sites are busy.
   */
  static int minScale(ExpressionSite site) {
    return 1;
  }

  private static SidecarConfiguration sidecar(
      DeploymentPlan plan, ExpressionFunction function, String namespace) {
    ExpressionSite site = function.site();
    List<SidecarConfiguration.SecretScope> scopes = new ArrayList<>();
    scopes.add(new SidecarConfiguration.SecretScope(BUILT_IN_SECRET_STORE, List.of()));
    if (!site.secrets().isEmpty()) {
      scopes.add(
          new SidecarConfiguration.SecretScope(
              Names.secretStore(plan.definitionResource()), List.copyOf(site.secrets())));
    }
    String callerNamespace = Optional.ofNullable(function.caller().namespace()).orElse(namespace);
    return new SidecarConfiguration(
        Names.daprConfiguration(site.appId(), plan.versionId()),
        List.of(),
        Map.of(),
        Optional.of(
            new SidecarConfiguration.AccessPolicy(function.caller().appId(), callerNamespace)),
        scopes);
  }

  private GenericKubernetesResource service(
      DeploymentPlan plan, ExpressionSite site, String namespace) {
    Map<String, String> labels = new LinkedHashMap<>(Labels.forPlan(plan));
    labels.put(Labels.STEP_TYPE, Labels.STEP_TYPE_JQ);
    Chart chart = Testing.chart();
    new Service(
        chart,
        site.appId(),
        ServiceProps.builder()
            .metadata(metadata(site.appId(), namespace, serviceLabels(labels)))
            .spec(
                ServiceSpec.builder()
                    .template(
                        ServiceSpecTemplate.builder()
                            .metadata(
                                ServiceSpecTemplateMetadata.builder()
                                    .labels(labels)
                                    .annotations(annotations(plan, site))
                                    .build())
                            .spec(
                                ServiceSpecTemplateSpec.builder()
                                    .serviceAccountName(config.jq().serviceAccount())
                                    .containers(List.of(container(plan, site)))
                                    .build())
                            .build())
                    .build())
            .build());
    return withProbeAndResources(DynamicResources.fromChart(chart));
  }

  /**
   * The Service's own labels add cluster-local visibility. That only stops external exposure, and
   * the access policy lives in the sidecar: an in-cluster client calling the pod or the Knative
   * route directly is stopped by the app API token alone.
   */
  private static Map<String, String> serviceLabels(Map<String, String> labels) {
    Map<String, String> service = new LinkedHashMap<>(labels);
    service.put(Labels.KNATIVE_VISIBILITY, "cluster-local");
    return service;
  }

  private Map<String, String> annotations(DeploymentPlan plan, ExpressionSite site) {
    Map<String, String> annotations = new LinkedHashMap<>();
    annotations.put("autoscaling.knative.dev/min-scale", String.valueOf(minScale(site)));
    annotations.put("dapr.io/enabled", "true");
    annotations.put("dapr.io/app-id", site.appId());
    annotations.put("dapr.io/app-port", StackSynthesizer.CONTAINER_PORT_VALUE);
    annotations.put("dapr.io/metrics-port", StackSynthesizer.STEP_DAPR_METRICS_PORT);
    annotations.put(
        StackSynthesizer.DAPR_CONFIG, Names.daprConfiguration(site.appId(), plan.versionId()));
    // Gives the token to the sidecar only; the container has its own reference in env().
    appTokenSecret().ifPresent(secret -> annotations.put(APP_TOKEN_SECRET, secret));
    return annotations;
  }

  /** No liveness probe: {@code /healthz} answers 503 while secrets are read (up to 60 s). */
  private ServiceSpecTemplateSpecContainers container(DeploymentPlan plan, ExpressionSite site) {
    return ServiceSpecTemplateSpecContainers.builder()
        .image(config.images().jq())
        .env(env(plan, site))
        .ports(
            List.of(
                ServiceSpecTemplateSpecContainersPorts.builder()
                    .containerPort(StackSynthesizer.CONTAINER_PORT)
                    .build()))
        .build();
  }

  /** The {@code dws-jq} configuration contract (see {@code dws-jq/testdata/contract/}). */
  private List<ServiceSpecTemplateSpecContainersEnv> env(DeploymentPlan plan, ExpressionSite site) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("JQ_EXPRESSION", site.expression());
    if (!site.variables().isEmpty()) {
      env.put("JQ_VARIABLES", json(site.variables()));
    }
    env.put("JQ_TIMEOUT", EVALUATION_TIMEOUT);
    if (!site.secrets().isEmpty()) {
      env.put("JQ_SECRET_STORE", Names.secretStore(plan.definitionResource()));
    }
    env.put("JQ_SITE", site.id());
    env.put(StructuredLogging.FORMAT_ENV, config.log().format());
    Stream<ServiceSpecTemplateSpecContainersEnv> literals =
        env.entrySet().stream()
            .map(
                entry ->
                    ServiceSpecTemplateSpecContainersEnv.builder()
                        .name(entry.getKey())
                        .value(literal(entry.getValue()))
                        .build());
    return Stream.concat(literals, appToken().stream()).toList();
  }

  /** The token as a reference the kubelet resolves; its value never passes through here. */
  private Optional<ServiceSpecTemplateSpecContainersEnv> appToken() {
    return appTokenSecret()
        .map(
            secret ->
                ServiceSpecTemplateSpecContainersEnv.builder()
                    .name(APP_TOKEN_ENV)
                    .valueFrom(
                        ServiceSpecTemplateSpecContainersEnvValueFrom.builder()
                            .secretKeyRef(
                                ServiceSpecTemplateSpecContainersEnvValueFromSecretKeyRef.builder()
                                    .name(secret)
                                    .key(APP_TOKEN_KEY)
                                    .build())
                            .build())
                    .build());
  }

  /** Escapes a value so the container receives it verbatim. */
  private static String literal(String value) {
    return EXPANDABLE_DOLLAR.matcher(value).replaceAll("\\$\\$");
  }

  private static String json(List<String> values) {
    try {
      return JSON.writeValueAsString(values);
    } catch (JsonProcessingException e) {
      throw new IllegalStateException("cannot serialize jq variables " + values, e);
    }
  }

  /**
   * Added to the synthesized map rather than built with cdk8s: its probe port and resource
   * quantities are jsii union types, which jsii binds to the first classloader that used them and
   * then fails to cast under another (as between Quarkus test applications).
   */
  @SuppressWarnings("unchecked")
  private static GenericKubernetesResource withProbeAndResources(
      GenericKubernetesResource service) {
    Map<String, Object> spec = (Map<String, Object>) service.getAdditionalProperties().get("spec");
    Map<String, Object> template = (Map<String, Object>) spec.get("template");
    Map<String, Object> pod = (Map<String, Object>) template.get("spec");
    Map<String, Object> container = ((List<Map<String, Object>>) pod.get("containers")).getFirst();
    container.put(
        "readinessProbe",
        Map.of("httpGet", Map.of("path", "/healthz", "port", StackSynthesizer.CONTAINER_PORT)));
    container.put(
        "resources",
        Map.of(
            "requests", Map.of("cpu", "50m", "memory", "32Mi"),
            "limits", Map.of("cpu", "250m", "memory", "128Mi")));
    return service;
  }

  private static ApiObjectMetadata metadata(
      String name, String namespace, Map<String, String> labels) {
    return ApiObjectMetadata.builder().name(name).namespace(namespace).labels(labels).build();
  }
}
