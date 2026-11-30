package io.dws.controller.compile.jq;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.dws.controller.model.CompiledNode;
import io.dws.controller.model.DeploymentPlan;
import io.dws.controller.model.FlowNode;
import io.dws.controller.model.FlowScope;
import io.dws.controller.model.OrchestratorSpec;
import io.dws.controller.model.SingleNodeDefinition;
import io.dws.controller.model.StepNode;
import io.dws.controller.model.StepService;
import io.dws.controller.model.TaskKind;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ClaimedAppIdsTest {

  @Test
  void givenV1DeploymentPlan_whenCollectingClaimedAppIds_thenClaimsStepsAndOrchestrator() {
    DeploymentPlan v1 =
        new DeploymentPlan(
            "order-flow",
            "v12345678",
            "order-flow@v12345678",
            "dws-def-order-flow-v12345678",
            "{}",
            List.of(
                new StepService("check-inventory", TaskKind.CALL_HTTP, "dws-call-http", Map.of()),
                new StepService(
                    "charge-card", TaskKind.CALL_OPENAPI, "dws-call-openapi", Map.of())),
            List.of(),
            new OrchestratorSpec(
                "order-flow-v12345678", "dws-orchestrator", "order-flow", 8080, 1, Map.of()));

    ClaimedAppIds claimed = ClaimedAppIds.of(v1);

    assertThat(claimed.claimants())
        .containsOnlyKeys("check-inventory", "charge-card", "order-flow");
    assertThat(claimed.claimantOf("check-inventory"))
        .isPresent()
        .get()
        .asString()
        .contains("check-inventory");
    assertThat(claimed.claimantOf("charge-card"))
        .isPresent()
        .get()
        .asString()
        .contains("charge-card");
    assertThat(claimed.claimantOf("order-flow"))
        .isPresent()
        .get()
        .asString()
        .contains("order-flow");
    assertThat(claimed.claimantOf("unknown")).isEmpty();
  }

  @Test
  void givenV2DeploymentPlan_whenCollectingClaimedAppIds_thenClaimsNodesAndFunctionAppIds() {
    SingleNodeDefinition.Envelope envelope =
        new SingleNodeDefinition.Envelope("order-flow", "order-flow@v12345678");
    FlowScope doScope = FlowScope.sequencer("do", List.of());

    CompiledNode callStep =
        new StepNode(
            "reserveItem",
            "reserve-item",
            "dws-def-order-flow-v12345678-reserve-item",
            "{}",
            Optional.of("reserve-item-fn"));
    CompiledNode setStep =
        new StepNode(
            "validateOrder",
            "validate-order",
            "dws-def-order-flow-v12345678-validate-order",
            "{}",
            Optional.empty());
    CompiledNode childFlow =
        new FlowNode(
            "reserveItems",
            "reserve-items",
            "dws-def-order-flow-v12345678-reserve-items",
            envelope,
            doScope,
            List.of(callStep));
    CompiledNode root =
        new FlowNode(
            "order-flow.main",
            "order-flow-main",
            "dws-def-order-flow-v12345678-order-flow-main",
            envelope,
            FlowScope.sequencer("main", List.of()),
            List.of(setStep, childFlow));

    DeploymentPlan v2 =
        DeploymentPlan.structural(
            "order-flow",
            "v12345678",
            "order-flow@v12345678",
            "dws-def-order-flow-v12345678",
            "{}",
            root);

    ClaimedAppIds claimed = ClaimedAppIds.of(v2);

    assertThat(claimed.claimants())
        .containsOnlyKeys(
            "order-flow-main",
            "validate-order",
            "reserve-items",
            "reserve-item",
            "reserve-item-fn");
    assertThat(claimed.claimantOf("order-flow-main")).contains("node 'order-flow.main'");
    assertThat(claimed.claimantOf("validate-order")).contains("node 'validateOrder'");
    assertThat(claimed.claimantOf("reserve-items")).contains("node 'reserveItems'");
    assertThat(claimed.claimantOf("reserve-item")).contains("node 'reserveItem'");
    assertThat(claimed.claimantOf("reserve-item-fn"))
        .contains("the function app ID of node 'reserveItem'");
  }

  @Test
  void givenClaimantMap_whenCreatingClaimedAppIds_thenCopiesDefensivelyAndPreservesClaimants() {
    Map<String, String> source = new LinkedHashMap<>();
    source.put("process-items-jq-while", "task 'processItemsJqWhile'");

    ClaimedAppIds claimed = ClaimedAppIds.of(source);
    source.put("other", "mutated");

    assertThat(claimed.claimants())
        .containsExactlyEntriesOf(Map.of("process-items-jq-while", "task 'processItemsJqWhile'"));
    assertThat(claimed.claimantOf("process-items-jq-while")).contains("task 'processItemsJqWhile'");
    assertThat(claimed.claimantOf("other")).isEmpty();
    assertThatThrownBy(() -> claimed.claimants().put("x", "y"))
        .isInstanceOf(UnsupportedOperationException.class);
  }
}
