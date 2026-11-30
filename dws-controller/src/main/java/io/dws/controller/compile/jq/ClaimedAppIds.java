package io.dws.controller.compile.jq;

import io.dws.controller.model.CompiledNode;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.OrchestratorSpec;
import io.dws.controller.model.StepNode;
import io.dws.controller.model.StepService;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The set of Dapr app IDs already claimed by a compiled workflow version, paired with a
 * human-readable claimant description for collision diagnostics (design §D1).
 */
public final class ClaimedAppIds {

  private static final ClaimedAppIds EMPTY = new ClaimedAppIds(Map.of());

  private final Map<String, String> claimants;

  private ClaimedAppIds(Map<String, String> claimants) {
    this.claimants = claimants;
  }

  public static ClaimedAppIds empty() {
    return EMPTY;
  }

  public static ClaimedAppIds of(Map<String, String> claimants) {
    Objects.requireNonNull(claimants, "claimants");
    if (claimants.isEmpty()) {
      return EMPTY;
    }
    Map<String, String> copy = new LinkedHashMap<>(claimants.size());
    for (Map.Entry<String, String> entry : claimants.entrySet()) {
      copy.put(
          Objects.requireNonNull(entry.getKey(), "appId"),
          Objects.requireNonNull(entry.getValue(), "claimant"));
    }
    return new ClaimedAppIds(Collections.unmodifiableMap(copy));
  }

  /**
   * Lists every app ID claimed by a compiled {@link DeploymentPlan}:
   *
   * <ul>
   *   <li>v1: every {@link StepService#name()} and the {@link OrchestratorSpec#appId()};
   *   <li>v2: every {@link CompiledNode#appId()} and every {@link StepNode#functionAppId()} in
   *       {@code flowStepGraph}.
   * </ul>
   */
  public static ClaimedAppIds of(DeploymentPlan plan) {
    Objects.requireNonNull(plan, "plan");
    Map<String, String> claims = new LinkedHashMap<>();

    for (StepService step : plan.steps()) {
      claims.putIfAbsent(step.name(), "step '" + step.name() + "'");
    }
    Optional.ofNullable(plan.orchestrator())
        .map(OrchestratorSpec::appId)
        .ifPresent(appId -> claims.putIfAbsent(appId, "orchestrator '" + appId + "'"));

    for (CompiledNode root : plan.flowStepGraph()) {
      for (CompiledNode node : root.flatten()) {
        claims.putIfAbsent(node.appId(), "node '" + node.nodeId() + "'");
        if (node instanceof StepNode step) {
          step.functionAppId()
              .ifPresent(
                  functionAppId ->
                      claims.putIfAbsent(
                          functionAppId, "the function app ID of node '" + node.nodeId() + "'"));
        }
      }
    }

    return claims.isEmpty() ? EMPTY : new ClaimedAppIds(Collections.unmodifiableMap(claims));
  }

  public Optional<String> claimantOf(String appId) {
    return Optional.ofNullable(claimants.get(appId));
  }

  public Map<String, String> asMap() {
    return claimants;
  }

  @Override
  public boolean equals(Object other) {
    return this == other
        || (other instanceof ClaimedAppIds that && claimants.equals(that.claimants));
  }

  @Override
  public int hashCode() {
    return claimants.hashCode();
  }

  @Override
  public String toString() {
    return "ClaimedAppIds" + claimants;
  }
}
