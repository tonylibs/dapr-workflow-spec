package io.dws.controller.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * The full, computed stack for one workflow definition version — the output of the pure compile
 * pass and the input to the apply pass. Serializable as-is for the {@code /plan} dry-run endpoint.
 *
 * @param workflow kebab-cased workflow name ({@code W}); used in every resource name/label
 * @param versionId {@code v<sha256-8>} of the normalized spec; stable across reruns
 * @param version public version string {@code <name>@v<sha256-8>}
 * @param definitionResource name of the immutable definition ConfigMap and Dapr Component ({@code
 *     dws-def-W-vN})
 * @param specText the definition text stored verbatim in the ConfigMap
 * @param steps one entry per deployable I/O task
 * @param bindings pub/sub topic bindings from emit/listen tasks
 * @param orchestrator the dedicated orchestrator Deployment for this version
 * @param oauthEndpoints canonical external-host/OAuth policy descriptors for Dapr synthesis
 * @param bindingComponents version-scoped Dapr output-binding Components for {@code call: asyncapi}
 *     steps
 * @param flowStepGraph the compiled Flow/Step graph (ADR 0002). Populated only by the v2 structural
 *     compiler; the v1 compiler leaves it empty. Append-only for the migration's duration.
 * @param trigger the version's normalized time trigger ({@code schedule}), or {@code null} when the
 *     definition has none. Rendered as the version's trigger ConfigMap for {@code
 *     dws-schedule-time}. Only the v1 compiler sets it; v2 rejects {@code schedule}.
 * @param expressionFunctions the version's {@code dws-jq} functions, which the apply pass renders
 *     and deploys; left out of the JSON when empty. Only the v1 compiler sets it, and only with
 *     {@code dws.jq.v1-enabled}.
 */
public record DeploymentPlan(
    String workflow,
    String versionId,
    String version,
    String definitionResource,
    String specText,
    List<StepService> steps,
    List<TopicBinding> bindings,
    OrchestratorSpec orchestrator,
    List<OAuthEndpoint> oauthEndpoints,
    List<BindingComponent> bindingComponents,
    List<CompiledNode> flowStepGraph,
    TriggerSpec trigger,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) List<ExpressionFunction> expressionFunctions) {

  public DeploymentPlan {
    steps = List.copyOf(steps);
    bindings = List.copyOf(bindings);
    oauthEndpoints = List.copyOf(oauthEndpoints);
    bindingComponents = List.copyOf(bindingComponents);
    flowStepGraph = List.copyOf(flowStepGraph);
    expressionFunctions = List.copyOf(expressionFunctions);
  }

  /** A copy of this plan that also deploys {@code functions}. */
  public DeploymentPlan withExpressionFunctions(List<ExpressionFunction> functions) {
    return new DeploymentPlan(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        steps,
        bindings,
        orchestrator,
        oauthEndpoints,
        bindingComponents,
        flowStepGraph,
        trigger,
        functions);
  }

  /** Compatibility constructor for plans without expression functions. */
  public DeploymentPlan(
      String workflow,
      String versionId,
      String version,
      String definitionResource,
      String specText,
      List<StepService> steps,
      List<TopicBinding> bindings,
      OrchestratorSpec orchestrator,
      List<OAuthEndpoint> oauthEndpoints,
      List<BindingComponent> bindingComponents,
      List<CompiledNode> flowStepGraph,
      TriggerSpec trigger) {
    this(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        steps,
        bindings,
        orchestrator,
        oauthEndpoints,
        bindingComponents,
        flowStepGraph,
        trigger,
        List.of());
  }

  /**
   * The v2 (structural) shape: identity fields plus the compiled graph's root, with every legacy
   * field empty. The mirror image of the v1 compatibility constructor below — v2 populates only
   * {@code flowStepGraph}, so its call site should name the graph rather than five empty legacy
   * collections.
   */
  public static DeploymentPlan structural(
      String workflow,
      String versionId,
      String version,
      String definitionResource,
      String specText,
      CompiledNode root) {
    return new DeploymentPlan(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        List.of(),
        List.of(),
        null,
        List.of(),
        List.of(),
        List.of(root),
        null);
  }

  /** Compatibility constructor for plans without a time trigger. */
  public DeploymentPlan(
      String workflow,
      String versionId,
      String version,
      String definitionResource,
      String specText,
      List<StepService> steps,
      List<TopicBinding> bindings,
      OrchestratorSpec orchestrator,
      List<OAuthEndpoint> oauthEndpoints,
      List<BindingComponent> bindingComponents,
      List<CompiledNode> flowStepGraph) {
    this(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        steps,
        bindings,
        orchestrator,
        oauthEndpoints,
        bindingComponents,
        flowStepGraph,
        null);
  }

  /**
   * Compatibility constructor for the v1 (legacy) shape: every existing call site that supplies the
   * legacy fields keeps compiling and gets an empty {@code flowStepGraph}.
   */
  public DeploymentPlan(
      String workflow,
      String versionId,
      String version,
      String definitionResource,
      String specText,
      List<StepService> steps,
      List<TopicBinding> bindings,
      OrchestratorSpec orchestrator,
      List<OAuthEndpoint> oauthEndpoints,
      List<BindingComponent> bindingComponents) {
    this(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        steps,
        bindings,
        orchestrator,
        oauthEndpoints,
        bindingComponents,
        List.of());
  }

  /** Compatibility constructor for plans with OAuth resources but no binding Components. */
  public DeploymentPlan(
      String workflow,
      String versionId,
      String version,
      String definitionResource,
      String specText,
      List<StepService> steps,
      List<TopicBinding> bindings,
      OrchestratorSpec orchestrator,
      List<OAuthEndpoint> oauthEndpoints) {
    this(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        steps,
        bindings,
        orchestrator,
        oauthEndpoints,
        List.of());
  }

  /** Compatibility constructor for plans without OAuth or binding resources. */
  public DeploymentPlan(
      String workflow,
      String versionId,
      String version,
      String definitionResource,
      String specText,
      List<StepService> steps,
      List<TopicBinding> bindings,
      OrchestratorSpec orchestrator) {
    this(
        workflow,
        versionId,
        version,
        definitionResource,
        specText,
        steps,
        bindings,
        orchestrator,
        List.of(),
        List.of());
  }
}
