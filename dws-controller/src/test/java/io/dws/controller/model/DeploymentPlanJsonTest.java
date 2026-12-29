package io.dws.controller.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import io.dws.controller.compile.V1OrchestratorCompiler;
import io.dws.controller.compile.jq.ExpressionSite;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DeploymentPlanJsonTest {

  private static final ObjectMapper JSON = new ObjectMapper().registerModule(new Jdk8Module());

  private static DeploymentPlan compiled() {
    ImageCatalog images =
        new ImageCatalog("a:1", "b:1", "c:1", "d:1", "e:1", "f:1", "g:1", "h:1", "o:1");
    return new V1OrchestratorCompiler(images, ignored -> "x".getBytes(StandardCharsets.UTF_8))
        .compile(
            """
            document:
              dsl: '1.0.0'
              namespace: test
              name: order
              version: '1.0.0'
            do:
              - noop:
                  set:
                    done: true
            """);
  }

  @Test
  @DisplayName("a compiled plan has no expression functions and no field for them in its JSON")
  void compiledPlanJsonHasNoExpressionFunctionField() {
    DeploymentPlan plan = compiled();

    JsonNode json = JSON.valueToTree(plan);

    assertThat(plan.expressionFunctions()).isEmpty();
    assertThat(json.has("expressionFunctions")).isFalse();
  }

  @Test
  @DisplayName("planned functions appear in the plan JSON")
  void plannedFunctionsAreSerialized() {
    ExpressionSite site =
        new ExpressionSite("a", "if", "a.jq.if", "a-jq-if", ".x", List.of(), Set.of());

    JsonNode json =
        JSON.valueToTree(
            compiled()
                .withExpressionFunctions(
                    List.of(new ExpressionFunction(site, new ExpressionCaller("a", null)))));

    assertThat(json.at("/expressionFunctions/0/site/appId").asText()).isEqualTo("a-jq-if");
    assertThat(json.at("/expressionFunctions/0/caller").has("namespace")).isFalse();
  }
}
