package io.dws.controller.compile;

import com.fasterxml.jackson.databind.JsonNode;
import io.dws.controller.compile.jq.ClaimedAppIds;
import io.dws.controller.compile.jq.ExpressionFunctions;
import io.dws.controller.compile.jq.ExpressionSite;
import io.dws.controller.compile.jq.ExpressionSiteFinder;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.ExpressionCaller;
import java.util.List;
import java.util.Set;
import lombok.experimental.UtilityClass;

/** Adds the {@code dws-jq} functions of a v1 version to its plan (ADR 0016). */
@UtilityClass
class V1ExpressionFunctions {

  /**
   * The plan with one function per expression site. The v1 orchestrator interprets the whole
   * definition, so it is the caller of every site. {@code schedule.on}, whose sites have another
   * caller, is rejected before this by {@link TimeSchedule}.
   *
   * @param plan the otherwise complete plan; its app IDs are taken
   * @param rawSpec the definition's raw tree
   * @param declaredSecrets the names declared in {@code use.secrets}
   * @throws CompilationException listing every expression that cannot become a function
   */
  static DeploymentPlan addTo(DeploymentPlan plan, JsonNode rawSpec, Set<String> declaredSecrets) {
    List<ExpressionSite> sites =
        ExpressionSiteFinder.find(rawSpec, plan.workflow(), ClaimedAppIds.of(plan));
    refuseSecretSites(sites);
    ExpressionCaller orchestrator = new ExpressionCaller(plan.orchestrator().appId(), null);
    return plan.withExpressionFunctions(
        ExpressionFunctions.plan(sites, site -> orchestrator, declaredSecrets));
  }

  /**
   * In-cluster clients can call a function past its access policy, so its result must not hold a
   * secret until the deployed {@code dws-jq} release checks Dapr's app API token. Version 0.1.0
   * ignores it (ADR 0016, direct calls inside the cluster).
   */
  private static void refuseSecretSites(List<ExpressionSite> sites) {
    List<String> errors =
        sites.stream()
            .filter(site -> !site.secrets().isEmpty())
            .map(
                site ->
                    site.subject()
                        + " reads $secrets, which a dws-jq function may not do yet (ADR 0016)")
            .toList();
    if (!errors.isEmpty()) {
      throw new CompilationException(errors);
    }
  }
}
