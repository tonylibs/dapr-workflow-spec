package io.dws.controller.k8s;

import io.dws.controller.config.DwsConfig;
import io.dws.controller.config.ImagePullSecretPolicy;
import io.dws.controller.events.EventPublisher;
import io.dws.controller.model.ApplyResult;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.StepService;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonDeletingOperation;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

/**
 * Apply pass: materializes a {@link DeploymentPlan} in the cluster, drives the rollout of a new
 * version over the previous one, and garbage-collects drained versions. All mutation is keyed on
 * the {@code dws.io/*} labels, so the cluster stays the single source of truth.
 */
@Slf4j
@ApplicationScoped
public class StackApplier {

  /** Dapr app-id annotation on the orchestrator pod template; equals the workflow name. */
  private static final String DAPR_APP_ID = "dapr.io/app-id";

  /**
   * Set by Knative Serving's webhook, never by the controller; an update must keep them (see {@link
   * #applyKnativeService}).
   */
  private static final List<String> KNATIVE_USER_INFO_ANNOTATIONS =
      List.of("serving.knative.dev/creator", "serving.knative.dev/lastModifier");

  private final KubernetesClient client;
  private final StackSynthesizer synthesizer;
  private final EventPublisher events;
  private final DwsConfig config;
  private final ObservabilityFlags observability;
  private final ExpressionFunctionDeployer expressionFunctions;
  private final String namespace;
  private final ImagePullSecretPolicy pullSecrets;

  /**
   * @throws IllegalArgumentException when a {@code dws.images.pull-secrets.*} value is malformed;
   *     the message names the offending key
   */
  public StackApplier(
      KubernetesClient client,
      StackSynthesizer synthesizer,
      EventPublisher events,
      DwsConfig config,
      ObservabilityFlags observability,
      ExpressionFunctionDeployer expressionFunctions) {
    this.client = client;
    this.synthesizer = synthesizer;
    this.events = events;
    this.config = config;
    this.observability = observability;
    this.expressionFunctions = expressionFunctions;
    this.namespace = config.namespace();
    this.pullSecrets = ImagePullSecretPolicy.from(config.images().pullSecrets());
  }

  /**
   * Deploys the plan. The definition ConfigMap is immutable, so it is only created when absent —
   * re-posting identical content resolves to the same version and changes nothing.
   */
  public ApplyResult apply(DeploymentPlan plan) {
    try {
      boolean alreadyDeployed =
          client.configMaps().inNamespace(namespace).withName(plan.definitionResource()).get()
              != null;

      if (!alreadyDeployed) {
        client
            .resource(synthesizer.definitionConfigMap(plan, namespace))
            .inNamespace(namespace)
            .create();
      }
      String createdAt = Instant.now().toString();
      if (alreadyDeployed) {
        events.definitionUpdated(plan.workflow(), plan.versionId(), createdAt);
      } else {
        events.definitionCreated(plan.workflow(), plan.versionId(), createdAt);
      }

      applyDynamic(
          ResourceContexts.DAPR_COMPONENT, synthesizer.configurationComponent(plan, namespace));
      for (GenericKubernetesResource endpoint : synthesizer.oauthHttpEndpoints(plan, namespace)) {
        applyDynamic(ResourceContexts.DAPR_HTTP_ENDPOINT, endpoint);
      }
      for (GenericKubernetesResource middleware :
          synthesizer.oauthMiddlewareComponents(plan, namespace)) {
        applyDynamic(ResourceContexts.DAPR_COMPONENT, middleware);
      }
      // Resolved per deploy (never throws; OFF on any doubt) so a flag change reaches a workflow
      // only on its next deploy. The same settings feed the Configurations and the orchestrator
      // that references them.
      ObservabilitySettings settings = observability.resolve(namespace);
      // Applied before any workload that names one: a sidecar whose Configuration is missing
      // crash-loops.
      for (GenericKubernetesResource configuration :
          synthesizer.daprConfigurations(plan, namespace, settings)) {
        applyDynamic(ResourceContexts.DAPR_CONFIGURATION, configuration);
      }
      // Returns once they are ready, so a function that cannot start fails the version before its
      // steps and orchestrator exist and before the previous version is drained.
      expressionFunctions.deploy(plan);
      for (GenericKubernetesResource binding : synthesizer.bindingComponents(plan, namespace)) {
        applyDynamic(ResourceContexts.DAPR_COMPONENT, binding);
      }
      for (GenericKubernetesResource service :
          synthesizer.knativeServices(
              plan,
              namespace,
              config.task().serviceAccount(),
              config.task().overrideServiceAccount(),
              pullSecrets)) {
        applyKnativeService(service);
      }
      for (GenericKubernetesResource policy : synthesizer.workflowAccessPolicies(plan, namespace)) {
        applyDynamic(ResourceContexts.WORKFLOW_ACCESS_POLICY, policy);
      }
      client
          .resource(
              synthesizer.orchestratorDeployment(
                  plan,
                  namespace,
                  config.orchestrator().serviceAccount(),
                  settings,
                  config.log().format()))
          .inNamespace(namespace)
          .createOr(NonDeletingOperation::update);
      // Checked on its own rather than under !alreadyDeployed: a version deployed before
      // scheduling existed gets its trigger on the next POST of the same text.
      synthesizer.triggerConfigMap(plan, namespace).ifPresent(this::createIfAbsent);

      rollOut(plan);

      log.info(
          "Applied workflow {} version {} (created={})",
          plan.workflow(),
          plan.version(),
          !alreadyDeployed);
      events.deploymentApplied(
          plan.workflow(), plan.versionId(), stepNames(plan), plan.orchestrator().appId());
      return new ApplyResult(plan.workflow(), plan.versionId(), plan.version(), !alreadyDeployed);
    } catch (RuntimeException e) {
      events.deploymentFailed(
          plan.workflow(),
          plan.versionId(),
          stepNames(plan),
          plan.orchestrator().appId(),
          e.getMessage());
      throw e;
    }
  }

  /** Immutable ConfigMaps are never updated (nor may the controller's Role update them). */
  private void createIfAbsent(ConfigMap configMap) {
    if (client.configMaps().inNamespace(namespace).withName(configMap.getMetadata().getName()).get()
        == null) {
      client.resource(configMap).inNamespace(namespace).create();
    }
  }

  private static List<String> stepNames(DeploymentPlan plan) {
    return plan.steps().stream().map(StepService::name).toList();
  }

  /** Marks superseded versions for drain, then collects any that already report zero replicas. */
  private void rollOut(DeploymentPlan plan) {
    for (Deployment previous : orchestrators(Labels.workflow(plan.workflow()))) {
      String versionId = versionOf(previous);
      if (versionId == null || versionId.equals(plan.versionId())) {
        continue;
      }
      markForDrain(previous);
      collectIfDrained(plan.workflow(), previous, versionId);
    }
  }

  /**
   * Periodic reconcile so drained versions are collected without waiting for the next POST. Drain
   * handling itself belongs to the orchestrator; the controller only observes the result.
   */
  public void reconcile() {
    for (Deployment deployment : orchestrators(Labels.managed())) {
      String workflow = deployment.getMetadata().getLabels().get(Labels.WORKFLOW);
      String versionId = versionOf(deployment);
      if (workflow != null && versionId != null && isDraining(deployment)) {
        collectIfDrained(workflow, deployment, versionId);
      }
    }
  }

  private void collectIfDrained(String workflow, Deployment deployment, String versionId) {
    if (!hasZeroReplicas(deployment)) {
      return;
    }
    log.info("Garbage-collecting drained version {} of workflow {}", versionId, workflow);
    deleteByLabels(Labels.version(workflow, versionId));
    events.deploymentCollected(workflow, versionId, orchestratorAppId(deployment, workflow));
  }

  private void markForDrain(Deployment deployment) {
    if (isDraining(deployment)) {
      return;
    }
    client
        .apps()
        .deployments()
        .inNamespace(namespace)
        .withName(deployment.getMetadata().getName())
        .edit(
            current ->
                new DeploymentBuilder(current)
                    .editMetadata()
                    .addToAnnotations(Labels.DRAIN, "true")
                    .endMetadata()
                    .build());
    String workflow = deployment.getMetadata().getLabels().get(Labels.WORKFLOW);
    events.deploymentDrained(
        workflow, versionOf(deployment), orchestratorAppId(deployment, workflow));
  }

  /** Orchestrator app-id from the pod-template annotation, falling back to the workflow name. */
  private static String orchestratorAppId(Deployment deployment, String workflow) {
    var template = deployment.getSpec() == null ? null : deployment.getSpec().getTemplate();
    var meta = template == null ? null : template.getMetadata();
    Map<String, String> annotations = meta == null ? null : meta.getAnnotations();
    String appId = annotations == null ? null : annotations.get(DAPR_APP_ID);
    return appId != null ? appId : workflow;
  }

  /** Removes every managed resource belonging to a workflow. */
  public boolean deleteWorkflow(String workflow) {
    boolean existed =
        !orchestrators(Labels.workflow(workflow)).isEmpty()
            || !client
                .configMaps()
                .inNamespace(namespace)
                .withLabels(Labels.workflow(workflow))
                .list()
                .getItems()
                .isEmpty();
    deleteByLabels(Labels.workflow(workflow));
    return existed;
  }

  private void deleteByLabels(Map<String, String> selector) {
    client.configMaps().inNamespace(namespace).withLabels(selector).delete();
    client.apps().deployments().inNamespace(namespace).withLabels(selector).delete();
    deleteDynamic(ResourceContexts.KNATIVE_SERVICE, selector);
    deleteDynamic(ResourceContexts.WORKFLOW_ACCESS_POLICY, selector);
    deleteDynamic(ResourceContexts.DAPR_COMPONENT, selector);
    deleteDynamic(ResourceContexts.DAPR_HTTP_ENDPOINT, selector);
    deleteDynamic(ResourceContexts.DAPR_CONFIGURATION, selector);
  }

  private void deleteDynamic(ResourceDefinitionContext context, Map<String, String> selector) {
    client.genericKubernetesResources(context).inNamespace(namespace).withLabels(selector).delete();
  }

  private void applyDynamic(ResourceDefinitionContext context, GenericKubernetesResource resource) {
    DynamicResources.apply(client, namespace, context, resource);
  }

  /**
   * Applies a step's Knative Service like {@link #applyDynamic}, first carrying over the user-info
   * annotations Knative's webhook stamped on the live object. The update is a full replace, and the
   * webhook rejects one that drops or changes {@code creator} (and {@code lastModifier} when the
   * spec is unchanged), so re-posting a definition or rolling a version over a kept step would
   * otherwise fail.
   */
  private void applyKnativeService(GenericKubernetesResource service) {
    Optional.ofNullable(
            client
                .genericKubernetesResources(ResourceContexts.KNATIVE_SERVICE)
                .inNamespace(namespace)
                .withName(service.getMetadata().getName())
                .get())
        .map(live -> live.getMetadata().getAnnotations())
        .ifPresent(live -> carryKnativeUserInfo(live, service));
    applyDynamic(ResourceContexts.KNATIVE_SERVICE, service);
  }

  private static void carryKnativeUserInfo(
      Map<String, String> live, GenericKubernetesResource service) {
    Map<String, String> annotations =
        new LinkedHashMap<>(
            Optional.ofNullable(service.getMetadata().getAnnotations()).orElseGet(Map::of));
    for (String key : KNATIVE_USER_INFO_ANNOTATIONS) {
      Optional.ofNullable(live.get(key)).ifPresent(value -> annotations.put(key, value));
    }
    service.getMetadata().setAnnotations(annotations);
  }

  private List<Deployment> orchestrators(Map<String, String> selector) {
    return client
        .apps()
        .deployments()
        .inNamespace(namespace)
        .withLabels(selector)
        .list()
        .getItems();
  }

  static String versionOf(Deployment deployment) {
    Map<String, String> labels = deployment.getMetadata().getLabels();
    return labels == null ? null : labels.get(Labels.VERSION);
  }

  static boolean isDraining(Deployment deployment) {
    Map<String, String> annotations = deployment.getMetadata().getAnnotations();
    return annotations != null && "true".equals(annotations.get(Labels.DRAIN));
  }

  /**
   * A Deployment that has not reported status yet has not drained — only an explicit zero counts.
   */
  private static boolean hasZeroReplicas(Deployment deployment) {
    return deployment.getStatus() != null
        && deployment.getStatus().getReplicas() != null
        && deployment.getStatus().getReplicas() == 0;
  }
}
