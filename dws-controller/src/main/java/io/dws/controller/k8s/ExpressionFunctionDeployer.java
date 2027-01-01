package io.dws.controller.k8s;

import io.dws.controller.compile.jq.ExpressionSite;
import io.dws.controller.config.DwsConfig;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionFunction;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Applies a plan's expression functions and waits for them, undoing its own changes when that
 * fails. Independent of the compiler strategy: it reads only the plan's identity and functions,
 * never its orchestrator.
 */
@ApplicationScoped
public class ExpressionFunctionDeployer {

  private final KubernetesClient client;
  private final ExpressionFunctionSynthesizer synthesizer;
  private final DeployClock clock;
  private final DwsConfig config;

  public ExpressionFunctionDeployer(
      KubernetesClient client,
      ExpressionFunctionSynthesizer synthesizer,
      DeployClock clock,
      DwsConfig config) {
    this.client = client;
    this.synthesizer = synthesizer;
    this.clock = clock;
    this.config = config;
  }

  /**
   * Returns once every function is ready; does nothing for a plan without functions.
   *
   * @throws ExpressionFunctionNotReadyException when a function fails, the time runs out, or a
   *     function would serve secrets without an app API token
   * @throws ExpressionFunctionConflictException when a Service belongs to someone else
   */
  public void deploy(DeploymentPlan plan) {
    if (plan.expressionFunctions().isEmpty()) {
      return;
    }
    requireAppTokenForSecrets(plan);
    String namespace = config.namespace();
    requireFreeServiceNames(plan, namespace);
    RevertibleApply applies = new RevertibleApply(client, namespace, plan.versionId());
    try {
      // A sidecar reads its Configuration and Components at startup, so both precede the Services.
      applyAll(
          applies,
          ResourceContexts.DAPR_CONFIGURATION,
          synthesizer.configurations(plan, namespace));
      applyAll(
          applies,
          ResourceContexts.DAPR_COMPONENT,
          synthesizer.secretStore(plan, namespace).stream().toList());
      for (GenericKubernetesResource service : synthesizer.services(plan, namespace)) {
        // Checked again at the write: another workflow may have taken the name since.
        applies.applyService(service, live -> requireFree(live, plan));
      }
      new FunctionReadinessGate(
              clock,
              config.jq().readyTimeout(),
              config.jq().serviceAccount(),
              synthesizer.appTokenSecret())
          .await(
              plan.versionId(),
              plan.expressionFunctions(),
              new FunctionServiceReader(client, namespace));
    } catch (RuntimeException e) {
      applies.undo(e);
      throw e;
    }
  }

  /**
   * The access policy is enforced in the sidecar, so without a token any pod could call a function
   * directly and read what it computes from {@code $secrets}.
   */
  private void requireAppTokenForSecrets(DeploymentPlan plan) {
    if (synthesizer.appTokenSecret().isPresent()) {
      return;
    }
    List<String> readers =
        plan.expressionFunctions().stream()
            .map(ExpressionFunction::site)
            .filter(site -> !site.secrets().isEmpty())
            .map(ExpressionSite::subject)
            .toList();
    if (!readers.isEmpty()) {
      throw ExpressionFunctionNotReadyException.failed(
          "Expression functions that read $secrets need an app API token; set"
              + " DWS_JQ_APP_TOKEN_SECRET to the name of a Secret that holds it: "
              + FunctionMessages.list(readers));
    }
  }

  /** Reports every taken name at once, before anything is written. */
  private void requireFreeServiceNames(DeploymentPlan plan, String namespace) {
    List<String> taken = new ArrayList<>();
    for (ExpressionFunction function : plan.expressionFunctions()) {
      DynamicResources.read(
              client, namespace, ResourceContexts.KNATIVE_SERVICE, function.site().appId())
          .flatMap(live -> conflict(function, live, plan))
          .ifPresent(taken::add);
    }
    failIfTaken(taken);
  }

  private static void requireFree(GenericKubernetesResource live, DeploymentPlan plan) {
    String appId = live.getMetadata().getName();
    failIfTaken(
        plan.expressionFunctions().stream()
            .filter(function -> function.site().appId().equals(appId))
            .flatMap(function -> conflict(function, live, plan).stream())
            .toList());
  }

  private static Optional<String> conflict(
      ExpressionFunction function, GenericKubernetesResource live, DeploymentPlan plan) {
    return ServiceOwners.refuseFunction(live, plan.workflow())
        .map(
            reason ->
                function.site().subject()
                    + ": Service '"
                    + function.site().appId()
                    + "' "
                    + reason);
  }

  private static void failIfTaken(List<String> taken) {
    if (!taken.isEmpty()) {
      throw new ExpressionFunctionConflictException(
          "Expression functions cannot be deployed: " + FunctionMessages.list(taken));
    }
  }

  private static void applyAll(
      RevertibleApply applies,
      ResourceDefinitionContext context,
      List<GenericKubernetesResource> resources) {
    resources.forEach(resource -> applies.apply(context, resource));
  }
}
